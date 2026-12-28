package io.github.limuyang2.okcronet

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import io.github.limuyang2.okcronet.demo.DemoViewModel
import io.github.limuyang2.okcronet.ui.OkCronetDemoApp
import io.github.limuyang2.okcronet.ui.theme.OkCronetTheme

class MainActivity : ComponentActivity() {

    private val demoViewModel: DemoViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OkCronetTheme {
                OkCronetDemoApp(viewModel = demoViewModel)
            }
        }
    }
}
