package main

// TURN-креды через VK Teams (перенесено из qWDTT, go_client/creds_teams.go):
// клиент регистрирует гостя VK Teams, сам создаёт звонок в OK Calls и берёт
// turn_server из ответа. Не нужны ни аккаунт VK, ни ссылка на звонок.
//
// Цепочка: гость → сессия → токен звонков → анонимный вход в OK → свой звонок.
// Каждая группа потоков (кэш кредов) получает своего гостя и свой звонок, свою
// квоту relay — как в режиме аккаунта: звонок на группу.
//
// Креды живут около 8 часов. Внешний кэш кредов 1.8.6 обновляет TURN каждые
// ~9 минут, поэтому fetchTeamsVkCreds держит свой кэш (по cacheID) и отдаёт уже
// выпущенные креды до их истечения, не регистрируя гостя заново.
//
// Токены, aimsid и пароли в логи и тексты ошибок не попадают.

import (
	"net"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	neturl "net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	tlsclient "github.com/bogdanfinn/tls-client"
	"github.com/bogdanfinn/tls-client/profiles"
	"github.com/google/uuid"
)

const (
	vkAuthModeTeams = "teams"
	// teamsHashPlaceholder стоит вместо хеша звонка, когда ключ создан без него:
	// в режиме VK Teams ссылка на звонок не нужна, хеш лишь различает группы
	// потоков в кэше кредов.
	teamsHashPlaceholder = "vkteams"

	teamsBaseURL = "https://u.myteam.vmailru.net/api/v149"
	teamsOKURL   = "https://calls.okcdn.ru/fb.do"
	teamsAppKey  = "CIAPPDKGDIHBABABA"
	// После "zm" — буква l, не цифра 1.
	teamsWimKey = "ic1zmlWFTdkiTnkL"

	teamsUserAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

	// Креды меняются за 30 минут до конца срока (qWDTT 1.5.1), чтобы смена
	// не совпадала с моментом, когда TURN их уже не принимает.
	teamsExpiryMargin     = 30 * time.Minute
	teamsMinInterval      = time.Second
	teamsRateLimitLockout = time.Minute
	teamsAttempts         = 3
	// Предохранитель: если креды раз за разом бракуются, гостей бесконечно
	// не регистрируем.
	teamsBudgetWindow = 10 * time.Minute
	// 162 потока = 9 звонков (teamsGroupsPerCall) плюс запас на повторы.
	teamsBudget = 30
	// Креды живут почти весь срок VK (~8 ч): за день регистрируется в 3–4 раза
	// меньше гостей. От залипания на нерабочем TURN защищают пометка «на
	// проверке» до первого READY (teams_disk.go) и сброс при массовом обрыве
	// (teamsDropStale); этот предел — только страховка от странного срока.
	teamsReuseMaxAge = 9 * time.Hour
)

// teamsPost отправляет один POST и возвращает разобранный JSON и значение
// заголовка Date (для поправки на часы устройства).
type teamsPost func(ctx context.Context, url, contentType, body string, headers map[string]string) (map[string]interface{}, string, error)

var (
	teamsMu          sync.Mutex
	teamsLastFetch   time.Time
	teamsLockedUntil time.Time
	teamsRecent      []time.Time // регистрации за teamsBudgetWindow

	teamsNewPost    = newTeamsPost
	teamsRetryDelay = time.Second

	// teamsMinted — креды VK Teams в этом запуске уже получались: тогда
	// отказ — временный, приложению о нём не сообщаем.
	teamsMinted atomic.Bool
)

// ─── Кэш выпущенных Teams-кредов (по cacheID группы потоков) ───
//
// Внешний кэш кредов 1.8.6 (getVkCredsCached) живёт ~9 минут и дёргает фетчер
// заново; этот кэш отдаёт те же креды, пока они живы, чтобы не регистрировать
// гостя каждые 9 минут.

type teamsCachedCred struct {
	creds   TurnCredentials
	mintedAt time.Time
}

var (
	teamsCredMu    sync.Mutex
	teamsCredCache = make(map[int]teamsCachedCred)
)

func teamsCacheGet(cacheID string) (TurnCredentials, bool) {
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	teamsDiskLoadLocked(time.Now())
	entry, ok := teamsCredCache[hashCacheKey(cacheID)]
	if !ok {
		return TurnCredentials{}, false
	}
	if time.Now().After(entry.creds.ExpiresAt) || time.Since(entry.mintedAt) > teamsReuseMaxAge {
		teamsForgetLocked(hashCacheKey(cacheID))
		return TurnCredentials{}, false
	}
	return entry.creds, true
}

func teamsCachePut(cacheID string, creds TurnCredentials) {
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	teamsDiskLoadLocked(time.Now())
	teamsCredCache[hashCacheKey(cacheID)] = teamsCachedCred{creds: creds, mintedAt: time.Now()}
	teamsDiskSaveLocked()
}

// processStartedAt — запуск этого процесса; креды, выпущенные раньше, взяты с диска.
var processStartedAt = time.Now()

// teamsCredsFromEarlierRun — у звонка креды прошлого запуска клиента.
func teamsCredsFromEarlierRun(link string, streamID int) bool {
	key := hashCacheKey(teamsCallKey(link, streamID))
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	entry, ok := teamsCredCache[key]
	return ok && entry.mintedAt.Before(processStartedAt)
}

// teamsDropStale — при обновлении кредов после обрыва или 486 кэш звонка
// выбрасывается, если креды выпущены раньше mintedBefore. Раньше «свежие
// креды» после обрыва брались из этого же кэша (журнал 09.12: «Переиспользую
// креды (живут ещё 6h49m)»), и квота 486 держалась по 5–8 минут. Обе группы
// делят звонок: вторая, пришедшая следом, получает уже новые креды первой.
func teamsDropStale(link string, streamID int, mintedBefore time.Time) bool {
	key := hashCacheKey(teamsCallKey(link, streamID))
	teamsCredMu.Lock()
	defer teamsCredMu.Unlock()
	entry, ok := teamsCredCache[key]
	if !ok || !entry.mintedAt.Before(mintedBefore) {
		return false
	}
	teamsForgetLocked(key)
	return true
}

// hashCacheKey делает из строкового ключа группы стабильное целое.
func hashCacheKey(s string) int {
	h := 0
	for _, r := range s {
		h = h*31 + int(r)
	}
	return h
}

// fetchTeamsVkCreds — источник кредов для режима teams под сигнатуру 1.8.6.
// Группа потоков различается по link (кэш getVkCredsCached зовёт фетчер с ним),
// так что каждая группа держит свой звонок.
func fetchTeamsVkCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	key := teamsCallKey(link, streamID)
	if creds, ok := teamsCacheGet(key); ok {
		log.Printf("[STREAM %d] [VK Teams] Переиспользую креды (живут ещё %v)",
			streamID, time.Until(creds.ExpiresAt).Truncate(time.Second))
		teamsMarkInUse(key)
		return creds.Username, creds.Password, cloneStringSlice(creds.ServerAddrs), nil
	}

	creds, err := fetchTeamsCredentials(ctx, link, streamID)
	if err != nil {
		return "", "", nil, err
	}
	teamsCachePut(key, creds)
	teamsMarkInUse(key)
	return creds.Username, creds.Password, cloneStringSlice(creds.ServerAddrs), nil
}

// teamsGroupsPerCall — сколько групп потоков (по workersPerGroup) делят один
// звонок VK Teams. Квота relay у звонка ограничена: на одном звонке больше ~20
// потоков ловят error 486 (Allocation Quota Reached), 18 работают стабильно.
//
// 2.1.6: при малом числе групп (≤ teamsOwnCallMaxGroups) у каждой группы свой
// звонок — смерть одного звонка уносит половину потоков, а не все (журнал
// 09–10.12: «ОБРЫВ ВСЕХ 18 из 18»). Задаётся в main после подсчёта групп.
var teamsGroupsPerCall = 2

const teamsOwnCallMaxGroups = 3

func setTeamsGroupsPerCall(numGroups int) {
	if numGroups <= teamsOwnCallMaxGroups {
		teamsGroupsPerCall = 1
	} else {
		teamsGroupsPerCall = 2
	}
}

// teamsCallKey — ключ кэша кредов: звонок на teamsGroupsPerCall групп.
// Раньше ключом был только link, и у ключа без хеша (teamsHashPlaceholder) все
// группы сидели в одном звонке — на «Максимальном» поднималось ~20 потоков из 162.
// Группа запрашивает креды со streamID = groupID*100 (group.go).
func teamsCallKey(link string, streamID int) string {
	groupID := streamID / 100
	if groupID < 1 {
		groupID = 1
	}
	return fmt.Sprintf("%s#%d", link, (groupID-1)/teamsGroupsPerCall)
}

// fetchTeamsCredentials регистрирует гостя и создаёт звонок. Регистрации идут
// строго по одной, с паузами и ограничением числа (teamsWait).
func fetchTeamsCredentials(ctx context.Context, _ string, streamID int) (TurnCredentials, error) {
	teamsMu.Lock()
	defer teamsMu.Unlock()

	var lastErr error
	for attempt := 1; attempt <= teamsAttempts; attempt++ {
		if err := teamsWait(ctx, attempt); err != nil {
			lastErr = err
			break
		}
		post, err := teamsNewPost()
		if err != nil {
			lastErr = err
			break
		}
		log.Printf("[STREAM %d] [VK Teams] Регистрирую гостя и создаю звонок (попытка %d/%d)...", streamID, attempt, teamsAttempts)
		creds, err := mintTeamsCredentials(ctx, post, time.Now)
		teamsLastFetch = time.Now()
		teamsRecent = append(teamsRecent, teamsLastFetch)
		if err == nil {
			log.Printf("[STREAM %d] [VK Teams] Креды получены: TURN %s, живут ещё %v",
				streamID, strings.Join(creds.ServerAddrs, ", "), time.Until(creds.ExpiresAt).Truncate(time.Minute))
			teamsMinted.Store(true)
			return creds, nil
		}
		lastErr = err
		// Остановка процесса обрывает запрос сама — это не ошибка VK (журнал 11.12, 17:34).
		if ctx.Err() != nil {
			return TurnCredentials{}, err
		}
		log.Printf("[STREAM %d] [VK Teams] Не вышло: %v", streamID, err)
		if strings.Contains(strings.ToLower(err.Error()), "rate limit") {
			teamsLockedUntil = time.Now().Add(teamsRateLimitLockout)
			break
		}
	}
	if ctx.Err() == nil && !teamsMinted.Load() {
		announceTeamsUnavailable(lastErr)
	}
	return TurnCredentials{}, lastErr
}

// teamsAnnouncedAt — под teamsMu. 2.2.57: не один раз за запуск, а не чаще раза
// в минуту: сообщение без сети приложение пропускает, и настоящий отказ терялся.
var teamsAnnouncedAt time.Time

// announceTeamsUnavailable сообщает приложению, что через
// VK Teams подключиться не вышло: строка VK_TEAMS_UNAVAILABLE| ловится в
// TunnelManager (при входе в аккаунт VK приложение переходит на аккаунт).
func announceTeamsUnavailable(err error) {
	if !teamsAnnouncedAt.IsZero() && time.Since(teamsAnnouncedAt) < time.Minute {
		return
	}
	teamsAnnouncedAt = time.Now()
	log.Printf("[VK Teams] Креды не получены: %v", err)
	fmt.Println("VK_TEAMS_UNAVAILABLE|")
}

// teamsWait выдерживает паузы перед регистрацией и проверяет ограничения.
// Вызывается под teamsMu.
func teamsWait(ctx context.Context, attempt int) error {
	if left := time.Until(teamsLockedUntil); left > 0 {
		return fmt.Errorf("VK Teams: пауза после rate limit ещё %v", left.Truncate(time.Second))
	}

	recent := teamsRecent[:0]
	for _, t := range teamsRecent {
		if time.Since(t) < teamsBudgetWindow {
			recent = append(recent, t)
		}
	}
	teamsRecent = recent
	if len(teamsRecent) >= teamsBudget {
		return fmt.Errorf("VK Teams: слишком много регистраций (%d за %v), жду", len(teamsRecent), teamsBudgetWindow)
	}

	wait := teamsMinInterval - time.Since(teamsLastFetch)
	if attempt > 1 {
		wait = time.Duration(attempt-1) * teamsRetryDelay
	}
	if wait <= 0 {
		return ctx.Err()
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(wait):
		return nil
	}
}

func newTeamsPost() (teamsPost, error) {
	client, err := tlsclient.NewHttpClient(tlsclient.NewNoopLogger(),
		tlsclient.WithTimeoutSeconds(20),
		tlsclient.WithClientProfile(profiles.Chrome_146),
		tlsclient.WithDialer(boundDialer(net.Dialer{Timeout: 15 * time.Second})),
		tlsclient.WithCookieJar(tlsclient.NewCookieJar()),
	)
	if err != nil {
		return nil, fmt.Errorf("VK Teams: create tls client: %w", err)
	}

	return func(ctx context.Context, url, contentType, body string, headers map[string]string) (map[string]interface{}, string, error) {
		req, err := fhttp.NewRequestWithContext(ctx, "POST", url, strings.NewReader(body))
		if err != nil {
			return nil, "", err
		}
		req.Header.Set("User-Agent", teamsUserAgent)
		req.Header.Set("Accept", "*/*")
		req.Header.Set("Content-Type", contentType)
		req.Header.Set("Origin", "https://myteam.mail.ru")
		req.Header.Set("Referer", "https://myteam.mail.ru/")
		for k, v := range headers {
			req.Header.Set(k, v)
		}

		resp, err := client.Do(req)
		if err != nil {
			return nil, "", err
		}
		defer resp.Body.Close()

		raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		if err != nil {
			return nil, "", err
		}
		var out map[string]interface{}
		if err := json.Unmarshal(raw, &out); err != nil {
			return nil, "", fmt.Errorf("HTTP %d, ответ не JSON", resp.StatusCode)
		}
		return out, resp.Header.Get("Date"), nil
	}, nil
}

// mintTeamsCredentials проходит всю цепочку: гость → сессия → токен звонков →
// анонимный вход в OK → новый звонок.
func mintTeamsCredentials(ctx context.Context, post teamsPost, now func() time.Time) (TurnCredentials, error) {
	deviceID := uuid.NewString()
	var serverDate string

	call := func(step, url, contentType, body string, headers map[string]string) (map[string]interface{}, error) {
		resp, date, err := post(ctx, url, contentType, body, headers)
		if err != nil {
			return nil, fmt.Errorf("VK Teams %s: %w", step, err)
		}
		serverDate = date
		return resp, nil
	}
	postJSON := func(step, path string, payload interface{}, headers map[string]string) (map[string]interface{}, error) {
		body, err := json.Marshal(payload)
		if err != nil {
			return nil, fmt.Errorf("VK Teams %s: %w", step, err)
		}
		return call(step, teamsBaseURL+path, "application/json", string(body), headers)
	}
	postForm := func(step, url string, form neturl.Values) (map[string]interface{}, error) {
		return call(step, url, "application/x-www-form-urlencoded", form.Encode(), nil)
	}
	need := func(step string, resp map[string]interface{}, key string) (string, error) {
		if v, ok := teamsFind(resp, key).(string); ok && v != "" {
			return v, nil
		}
		return "", fmt.Errorf("VK Teams %s: в ответе нет %s (%s)", step, key, teamsErrorSummary(resp))
	}

	// 1. Гость
	resp, err := postJSON("guest", "/rapi/auth/guest", map[string]interface{}{
		"reqId":  fmt.Sprintf("78200-%d", now().Unix()),
		"params": map[string]interface{}{"name": generateName(), "scopes": []string{"calls/probe"}},
	}, nil)
	if err != nil {
		return TurnCredentials{}, err
	}
	guestToken, err := need("guest", resp, "token")
	if err != nil {
		return TurnCredentials{}, err
	}
	sn, err := need("guest", resp, "sn")
	if err != nil {
		return TurnCredentials{}, err
	}

	// 2. Сессия
	resp, err = postForm("startSession", teamsBaseURL+"/wim/aim/startSession", neturl.Values{
		"ts":             {strconv.FormatInt(now().Unix(), 10)},
		"a":              {guestToken},
		"userSn":         {sn},
		"k":              {teamsWimKey},
		"view":           {"online"},
		"clientName":     {"webVKTeams"},
		"language":       {"en-US"},
		"deviceId":       {deviceID},
		"sessionTimeout": {"2592000"},
		"assertCaps":     {"094613584C7F11D18222444553540000,0946135C4C7F11D18222444553540000"},
		"events":         {"myInfo,presence,webrtcMsg"},
	})
	if err != nil {
		return TurnCredentials{}, err
	}
	aimsid, err := need("startSession", resp, "aimsid")
	if err != nil {
		return TurnCredentials{}, err
	}

	// 3. Токен платформы звонков
	resp, err = postJSON("getAuthToken", "/rapi/okcalls/getAuthToken", map[string]interface{}{
		"reqId":  fmt.Sprintf("10711-%d", now().Unix()),
		"aimsid": aimsid,
	}, map[string]string{"X-Teams-Aimsid": aimsid})
	if err != nil {
		return TurnCredentials{}, err
	}
	authToken, err := need("getAuthToken", resp, "token")
	if err != nil {
		return TurnCredentials{}, err
	}

	// 4. Анонимный вход в OK Calls
	sessionData, err := json.Marshal(map[string]interface{}{
		"version":        3,
		"device_id":      deviceID,
		"client_version": "1.1",
		"client_type":    "SDK_JS",
		"auth_token":     authToken,
	})
	if err != nil {
		return TurnCredentials{}, fmt.Errorf("VK Teams anonymLogin: %w", err)
	}
	resp, err = postForm("anonymLogin", teamsOKURL, neturl.Values{
		"method":          {"auth.anonymLogin"},
		"application_key": {teamsAppKey},
		"format":          {"JSON"},
		"session_data":    {string(sessionData)},
	})
	if err != nil {
		return TurnCredentials{}, err
	}
	sessionKey, err := need("anonymLogin", resp, "session_key")
	if err != nil {
		return TurnCredentials{}, err
	}

	// 5. Свой звонок
	resp, err = postForm("startConversation", teamsOKURL, neturl.Values{
		"method":          {"vchat.startConversation"},
		"application_key": {teamsAppKey},
		"format":          {"JSON"},
		"session_key":     {sessionKey},
		"anonymToken":     {authToken},
		"conversationId":  {uuid.NewString()},
		"isVideo":         {"false"},
		"protocolVersion": {"6"},
		"createJoinLink":  {"true"},
	})
	if err != nil {
		return TurnCredentials{}, err
	}
	turn, ok := teamsFind(resp, "turn_server").(map[string]interface{})
	if !ok {
		return TurnCredentials{}, fmt.Errorf("VK Teams startConversation: в ответе нет turn_server (%s)", teamsErrorSummary(resp))
	}
	user, _ := turn["username"].(string)
	pass, _ := turn["credential"].(string)
	var urls []string
	if list, ok := turn["urls"].([]interface{}); ok {
		for _, item := range list {
			if s, ok := item.(string); ok {
				urls = append(urls, s)
			}
		}
	}
	addresses := turnURLsToAddresses(urls)
	if user == "" || pass == "" || len(addresses) == 0 {
		return TurnCredentials{}, fmt.Errorf("VK Teams startConversation: неполный turn_server")
	}

	minted := now()
	return TurnCredentials{
		Username:    user,
		Password:    pass,
		ServerAddrs: addresses,
		ExpiresAt:   teamsExpiry(user, serverDate, minted),
	}, nil
}

// teamsExpiry: username начинается с unix-времени окончания по часам сервера.
// Остаток считается по заголовку Date, чтобы неверные часы телефона не ломали
// кэш. Если время не разобрать — короткий срок, как у обычных кредов VK.
func teamsExpiry(username, serverDate string, now time.Time) time.Time {
	fallback := now.Add(credentialLifetime - cacheSafetyMargin)
	head, _, _ := strings.Cut(username, ":")
	unix, err := strconv.ParseInt(head, 10, 64)
	if err != nil {
		return fallback
	}
	serverNow := now
	if t, err := fhttp.ParseTime(serverDate); err == nil {
		serverNow = t
	}
	left := time.Unix(unix, 0).Sub(serverNow) - teamsExpiryMargin
	if left <= 0 || left > 48*time.Hour {
		return fallback
	}
	return now.Add(left)
}

// teamsFind ищет первое непустое значение ключа на любой глубине.
func teamsFind(node interface{}, key string) interface{} {
	switch v := node.(type) {
	case map[string]interface{}:
		if found, ok := v[key]; ok && found != nil && found != "" {
			return found
		}
		for _, child := range v {
			if found := teamsFind(child, key); found != nil {
				return found
			}
		}
	case []interface{}:
		for _, child := range v {
			if found := teamsFind(child, key); found != nil {
				return found
			}
		}
	}
	return nil
}

// teamsErrorSummary берёт из ответа только коды и тексты ошибок: остальное
// может содержать токены.
func teamsErrorSummary(resp map[string]interface{}) string {
	var parts []string
	for _, key := range []string{"error_code", "error_msg", "code", "statusCode", "statusText", "reason"} {
		switch v := teamsFind(resp, key).(type) {
		case string:
			parts = append(parts, key+"="+truncateVKCallsLog(v, 120))
		case float64:
			parts = append(parts, key+"="+strconv.FormatInt(int64(v), 10))
		}
	}
	if len(parts) == 0 {
		return "без кода ошибки"
	}
	return strings.Join(parts, ", ")
}
