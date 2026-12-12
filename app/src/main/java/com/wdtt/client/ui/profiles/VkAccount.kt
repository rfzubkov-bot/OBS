package com.wdtt.client.ui.profiles

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wdtt.client.vkauth.VkSession

/** Whether a VK account is signed in; re-read when the screen resumes (after the login page). */
@Composable
fun rememberVkSignedIn(): MutableState<Boolean> {
    val state = remember { mutableStateOf(VkSession.hasSessionCookie()) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) state.value = VkSession.hasSessionCookie()
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return state
}

/** Formal texts of the VK account features. */
object VkAccountText {
    const val SIGNED_IN = "Вход в аккаунт VK выполнен.\nПриложение создаёт ссылку на звонок, если она не указана в профиле."
    const val SIGNED_OUT = "Вход в аккаунт VK не выполнен.\nСсылку на звонок можно указать в профиле вручную."
    const val SIGN_IN = "Войти через VK"
    const val SIGN_OUT = "Выйти из аккаунта"
    const val SIGN_OUT_TITLE = "Выйти из аккаунта VK?"
    const val SIGN_OUT_BODY = "Сессия будет удалена с этого устройства.\nСсылки на звонок перестанут создаваться автоматически."
    const val CREATE_LINK = "Создать ссылку через VK"
    const val CREATE_NEW_LINK = "Создать новую ссылку через VK"
    const val CREATING = "Создание ссылки…"
    const val CREATED = "Ссылка на звонок создана."
    const val LOGIN_CANCELLED = "Вход не выполнен."
}

/**
 * The signed-in VK account: photo, name and id. Shows the stored copy at once,
 * then asks VK in the background (at most every few hours).
 */
@androidx.compose.runtime.Composable
fun VkProfileCard(signedIn: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var profile by remember { mutableStateOf(com.wdtt.client.vkauth.VkProfiles.cached(context)) }
    var photo by remember { mutableStateOf(com.wdtt.client.vkauth.VkProfiles.cachedPhoto(context)) }
    androidx.compose.runtime.LaunchedEffect(signedIn) {
        if (!signedIn) {
            // Signed out (here or elsewhere): the next account must not show the old one.
            com.wdtt.client.vkauth.VkProfiles.clear(context)
            profile = null; photo = null
            return@LaunchedEffect
        }
        com.wdtt.client.vkauth.VkProfiles.refresh(context)?.let { profile = it }
        photo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.wdtt.client.vkauth.VkProfiles.cachedPhoto(context)
        }
    }
    if (!signedIn) return
    val p = profile
    androidx.compose.foundation.layout.Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = androidx.compose.ui.Modifier.padding(vertical = 4.dp),
    ) {
        val avatar = androidx.compose.ui.Modifier
            .size(48.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
        val bmp = photo
        if (bmp != null) {
            androidx.compose.foundation.Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Фото профиля VK",
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = avatar,
            )
        } else {
            androidx.compose.foundation.layout.Box(
                avatar.background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                androidx.compose.material3.Text(
                    p?.name?.firstOrNull()?.uppercase() ?: "VK",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        androidx.compose.foundation.layout.Spacer(androidx.compose.ui.Modifier.width(12.dp))
        androidx.compose.foundation.layout.Column {
            androidx.compose.material3.Text(
                p?.name?.ifBlank { null } ?: "Аккаунт VK",
                style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            androidx.compose.material3.Text(
                if (p != null) "id${p.id}" else "Загрузка профиля…",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
