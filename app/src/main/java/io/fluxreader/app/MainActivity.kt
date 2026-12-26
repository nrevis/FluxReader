package io.fluxreader.app

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import io.fluxreader.app.ui.FluxReaderApp

class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { FluxReaderApp(viewModel) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        viewModel.handleTrimMemory(level)
    }

    private fun handlesSpeedKey(keyCode: Int): Boolean =
        (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) &&
            viewModel.route.value == AppRoute.SPEED && viewModel.settings.value.speedVolumeKeysEnabled

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handlesSpeedKey(keyCode) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!handlesSpeedKey(keyCode)) return super.onKeyUp(keyCode, event)
        if (!event.isCanceled) {
            when {
                event.eventTime - event.downTime < 500L -> viewModel.speedToggle()
                keyCode == KeyEvent.KEYCODE_VOLUME_UP -> viewModel.speedNextSentence()
                else -> viewModel.speedPreviousSentence()
            }
        }
        return true
    }
}
