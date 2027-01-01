package com.photosearch

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.photosearch.ui.MainScreen
import com.photosearch.ui.MainViewModel
import com.photosearch.ui.theme.PhotoSearchTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PhotoSearchTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val viewModel: MainViewModel = viewModel()
                    MainScreen(viewModel = viewModel)
                    // v1.0.21: while a backup restore swaps the DB, show a progress dialog that cannot be dismissed,
                    // so the user cannot operate on the DB and the main thread never waits on the restore lock.
                    val restoring by com.photosearch.data.PhotoDatabase.restoreUiState.collectAsState()
                    if (restoring) {
                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { },
                            title = { androidx.compose.material3.Text("백업 복원 중") },
                            text = {
                                androidx.compose.foundation.layout.Row(
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)
                                ) {
                                    androidx.compose.material3.CircularProgressIndicator()
                                    androidx.compose.material3.Text("백업을 복원하고 데이터베이스를 준비하고 있어요. 잠시만 기다려 주세요.")
                                }
                            },
                            confirmButton = { }
                        )
                    }
                }
            }
        }
    }
}
