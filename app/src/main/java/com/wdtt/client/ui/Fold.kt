package com.wdtt.client.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

/** Показана ли вкладка сейчас: соседние вкладки остаются собранными за экраном. */
val LocalTabShown = compositionLocalOf { true }

/** 3.0.9: «раскрыто» у плитки; после ухода на другую вкладку она снова свёрнута. */
@Composable
fun rememberFold(key: Any? = null): MutableState<Boolean> {
    val shown = LocalTabShown.current
    val open = remember(key) { mutableStateOf(false) }
    LaunchedEffect(shown) { if (!shown) open.value = false }
    return open
}
