package com.omnicode.ai.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.ui.unit.dp
import com.omnicode.ai.runtime.LinuxRuntimeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun WorkspaceScreen(runtime: LinuxRuntimeManager) {
    var rootDir by remember { mutableStateOf(runtime.workspaceDir.canonicalFile) }
    var currentDir by remember { mutableStateOf(rootDir) }
    var selectedFile by remember { mutableStateOf<File?>(null) }
    var fileContent by remember { mutableStateOf("") }
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var hasAccess by remember { mutableStateOf(runtime.hasAllFilesAccess()) }
    var chosenPath by remember { mutableStateOf(runtime.chosenSharedPath()) }
    var statusMsg by remember { mutableStateOf("") }

    fun switchRoot() {
        rootDir = runtime.workspaceDir.canonicalFile
        currentDir = rootDir
        selectedFile = null
        chosenPath = runtime.chosenSharedPath()
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            statusMsg = runtime.setSharedWorkspaceFromTree(uri)
            hasAccess = runtime.hasAllFilesAccess()
            switchRoot()
        }
    }

    // After the user returns from the Android settings page, check the permission again.
    DisposableEffect(Unit) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = runtime.hasAllFilesAccess()
                if (runtime.workspaceDir.canonicalFile != rootDir) switchRoot()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    fun isInsideWorkspace(file: File): Boolean {
        val path = file.canonicalPath
        return path == rootDir.path || path.startsWith(rootDir.path + File.separator)
    }

    suspend fun loadFiles(dir: File) {
        val result = withContext(Dispatchers.IO) {
            if (!isInsideWorkspace(dir)) emptyList()
            else dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) ?: emptyList()
        }
        files = result
    }

    LaunchedEffect(currentDir) { loadFiles(currentDir) }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Project folder", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (chosenPath != null && hasAccess) chosenPath!! else "App folder (private)",
                    style = MaterialTheme.typography.bodySmall
                )
                if (chosenPath != null && !hasAccess) {
                    Text("File access is off, so the app folder is used.", style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!hasAccess) {
                        Button(onClick = {
                            if (Build.VERSION.SDK_INT >= 30) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    )
                                } catch (_: Exception) {
                                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                }
                            }
                        }) { Text("Allow file access") }
                    } else {
                        Button(onClick = { folderPicker.launch(null) }) { Text("Choose folder") }
                    }
                    if (chosenPath != null) {
                        OutlinedButton(onClick = {
                            statusMsg = runtime.setSharedWorkspace(null)
                            switchRoot()
                        }) { Text("Use app folder") }
                    }
                }
                if (statusMsg.isNotEmpty()) Text(statusMsg, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (currentDir.canonicalPath != rootDir.canonicalPath) {
                    IconButton(onClick = {
                        val parent = currentDir.parentFile?.canonicalFile
                        if (parent != null && isInsideWorkspace(parent)) currentDir = parent
                    }) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") }
                }
                Text(currentDir.name, style = MaterialTheme.typography.titleLarge)
            }
            Row {
                IconButton(onClick = { scope.launch { loadFiles(currentDir) } }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                }
                Button(onClick = {
                    scope.launch {
                        busy = true
                        withContext(Dispatchers.IO) {
                            File(currentDir, "script_${System.currentTimeMillis()}.py")
                                .writeText("# OmniCode AI Workspace File\nprint('Hello from Ubuntu!')\n")
                        }
                        loadFiles(currentDir)
                        busy = false
                    }
                }, enabled = !busy) { Text("+ File") }
            }
        }

        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        if (selectedFile != null) {
            Text("Editing: ${selectedFile!!.name}", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(
                value = fileContent,
                onValueChange = { fileContent = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                enabled = !busy
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val target = selectedFile
                    if (target != null && isInsideWorkspace(target)) {
                        scope.launch {
                            busy = true
                            withContext(Dispatchers.IO) { target.writeText(fileContent) }
                            selectedFile = null
                            loadFiles(currentDir)
                            busy = false
                        }
                    }
                }, enabled = !busy) { Text("Save") }
                OutlinedButton(onClick = { selectedFile = null }, enabled = !busy) { Text("Close") }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(files, key = { it.absolutePath }) { file ->
                    ListItem(
                        headlineContent = { Text(file.name) },
                        leadingContent = { Icon(if (file.isDirectory) Icons.Default.Folder else Icons.Default.Code, null) },
                        trailingContent = {
                            IconButton(onClick = {
                                if (isInsideWorkspace(file) && file.canonicalPath != rootDir.path) {
                                    scope.launch {
                                        busy = true
                                        withContext(Dispatchers.IO) { file.deleteRecursively() }
                                        loadFiles(currentDir)
                                        busy = false
                                    }
                                }
                            }, enabled = !busy) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
                        },
                        modifier = Modifier.clickable(enabled = !busy) {
                            val canon = file.canonicalFile
                            if (isInsideWorkspace(canon)) {
                                if (canon.isDirectory) currentDir = canon
                                else if (canon.length() <= 2 * 1024 * 1024) {
                                    scope.launch {
                                        busy = true
                                        val text = withContext(Dispatchers.IO) {
                                            runCatching { canon.readText() }.getOrElse { "Unable to open file: ${it.message}" }
                                        }
                                        selectedFile = canon
                                        fileContent = text
                                        busy = false
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}
