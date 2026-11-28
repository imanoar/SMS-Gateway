package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.GatewayViewModel
import com.example.ui.TukriGatewayRoot
import com.example.ui.theme.TukriGatewayTheme

class MainActivity : ComponentActivity() {

    private val viewModel: GatewayViewModel by viewModels {
        GatewayViewModel.Factory((application as TukriGatewayApp).container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            TukriGatewayTheme(themePreference = settings.themePreference) {
                TukriGatewayRoot(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshTelemetry()
    }
}
