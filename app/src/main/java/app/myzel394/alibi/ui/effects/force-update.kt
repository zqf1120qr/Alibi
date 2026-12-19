package app.myzel394.alibi.ui.effects

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.LocalDateTime

@Composable
fun rememberElapsedSeconds(
    startTime: LocalDateTime,
    enabled: Boolean = true,
): Long {
    var elapsedSeconds by remember(startTime) { mutableLongStateOf(0L) }

    LaunchedEffect(startTime, enabled) {
        if (!enabled) {
            elapsedSeconds = 0L
            return@LaunchedEffect
        }
        while (true) {
            elapsedSeconds = Duration.between(startTime, LocalDateTime.now()).seconds.coerceAtLeast(0L)
            delay(1000L)
        }
    }

    return elapsedSeconds
}

@Composable
fun OnLifecycleEvent(onEvent: (owner: LifecycleOwner, event: Lifecycle.Event) -> Unit) {
    val eventHandler = rememberUpdatedState(onEvent)
    val lifecycleOwner = rememberUpdatedState(LocalLifecycleOwner.current)

    DisposableEffect(lifecycleOwner.value) {
        val lifecycle = lifecycleOwner.value.lifecycle
        val observer = LifecycleEventObserver { owner, event ->
            eventHandler.value(owner, event)
        }

        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }
}

@Composable
fun rememberLifecycleTick(
    events: Array<Lifecycle.Event> = arrayOf(
        Lifecycle.Event.ON_RESUME
    ),
): Int {
    var tick by remember { mutableIntStateOf(0) }

    OnLifecycleEvent { _, event ->
        if (events.contains(event)) {
            tick += 1
        }
    }

    return tick
}