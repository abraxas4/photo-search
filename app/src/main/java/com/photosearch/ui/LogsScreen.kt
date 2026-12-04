package com.photosearch.ui

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.photosearch.utils.AppLogger

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    
    var crashContent by remember { mutableStateOf("Loading...") }
    var logContent by remember { mutableStateOf("Loading...") }
    var category by remember { mutableStateOf(com.photosearch.utils.LogFilter.Category.ALL) }
    // Filtered view of the full log file (the file itself is untouched)
    val filtered = remember(logContent, category) { com.photosearch.utils.LogFilter.filter(logContent, category) }
    
    LaunchedEffect(Unit) {
        crashContent = AppLogger.getCrashContent()
        logContent = AppLogger.getLogContent()
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("App Logs") },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { com.photosearch.utils.LogShare.share(context) }) {
                        Icon(Icons.Default.Share, contentDescription = "Share")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // Limits & thresholds (approved and provisional), so the user can see every rule in effect
            Card(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Limits & thresholds", style = MaterialTheme.typography.titleMedium)
                    com.photosearch.utils.Limits.lines().forEach { line ->
                        Text("• $line", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // Crash Log Section
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (crashContent.contains("No crash")) {
                        MaterialTheme.colorScheme.surfaceVariant
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                )
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Last Crash",
                            style = MaterialTheme.typography.titleMedium
                        )
                        TextButton(onClick = {
                            clipboardManager.setText(AnnotatedString(crashContent))
                        }) {
                            Text("Copy")
                        }
                    }
                    
                    Spacer(Modifier.height(8.dp))
                    
                    Text(
                        text = crashContent,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            
            // App Log Section
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Recent Activity",
                            style = MaterialTheme.typography.titleMedium
                        )
                        TextButton(onClick = {
                            // Copy = the filtered view, all matching entries (not only the ones shown)
                            try {
                                clipboardManager.setText(AnnotatedString(filtered.joinToString("\n")))
                                android.widget.Toast.makeText(context, "${category.label}: ${filtered.size}개 복사", android.widget.Toast.LENGTH_SHORT).show()
                            } catch (t: Throwable) {
                                // very large text can exceed the clipboard's Binder limit; Share sends the file instead
                                AppLogger.e("LogsScreen", "LOG_COPY_FAILED: ${category.label} ${filtered.size} entries: ${t.javaClass.simpleName}: ${t.message}", t)
                                android.widget.Toast.makeText(context, "복사 실패 (너무 큼) - 공유 버튼을 쓰세요", android.widget.Toast.LENGTH_LONG).show()
                            }
                        }) {
                            Text("Copy")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        com.photosearch.utils.LogFilter.Category.values().forEach { c ->
                            FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c.label) })
                        }
                    }
                    Text(
                        text = "${filtered.size} entries" + if (filtered.size > 100) " (last 100 shown; Copy/Share include all)" else "",
                        style = MaterialTheme.typography.labelSmall
                    )
                    
                    Spacer(Modifier.height(8.dp))
                    
                    Text(
                        text = filtered.takeLast(100).joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
