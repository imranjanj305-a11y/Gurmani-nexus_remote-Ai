
package com.germani.nexus

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val store = Store(applicationContext)

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    App(store)
                }
            }
        }
    }
}

@Composable
fun App(store: Store) {
    var paired by remember {
        mutableStateOf(store.token.isNotEmpty())
    }

    if (paired) {
        StatusScreen(store) {
            store.clear()
            paired = false
        }
    } else {
        PairScreen(store) {
            paired = true
        }
    }
}

@Composable
fun PairScreen(
    store: Store,
    onDone: () -> Unit
) {
    var url by remember { mutableStateOf(store.serverUrl) }
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(DeviceInfo.model()) }
    var msg by remember { mutableStateOf("") }

    val scope = rememberCoroutineScope()

    Column(
        Modifier
            .padding(24.dp)
            .statusBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Pair this device",
            style = MaterialTheme.typography.headlineSmall
        )

        Text(
            "Create a pairing code in your dashboard " +
                "and enter it here."
        )

        OutlinedTextField(
            url,
            { url = it },
            label = { Text("Server URL (https://...)") },
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            code,
            { code = it },
            label = { Text("Pairing code") },
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            name,
            { name = it },
            label = { Text("Device name") },
            modifier = Modifier.fillMaxWidth()
        )

        Button(
            onClick = {
                scope.launch {
                    msg = "Pairing..."

                    val result = Api.pair(
                        url.trim().trimEnd('/'),
                        code,
                        name
                    )

                    result.onSuccess {
                        store.serverUrl = url
                        store.token = it
                        onDone()
                    }.onFailure {
                        msg = it.message ?: "Pairing error"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Pair")
        }

        if (msg.isNotEmpty()) {
            Text(msg)
        }
    }
}

@Composable
fun StatusScreen(
    store: Store,
    onUnpair: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var status by remember {
        mutableStateOf(DeviceInfo.status(context))
    }

    var message by remember {
        mutableStateOf("Connected")
    }

    var commands by remember {
        mutableStateOf<List<RemoteCommand>>(emptyList())
    }

    var busyCommandId by remember {
        mutableStateOf<Int?>(null)
    }

    // Send device status every 60 seconds.
    LaunchedEffect(Unit) {
        while (true) {
            status = DeviceInfo.status(context)

            Api.heartbeat(
                store.serverUrl,
                store.token,
                status
            ).onSuccess {
                message = "Device status sent"
            }.onFailure {
                message = "Status error: ${it.message}"
            }

            delay(60_000)
        }
    }

    // Check for remote commands every 15 seconds.
    LaunchedEffect(Unit) {
        while (true) {
            Api.getCommands(
                store.serverUrl,
                store.token
            ).onSuccess { received ->
                if (received.isNotEmpty()) {
                    val existingIds = commands.map { it.id }.toSet()

                    commands = commands + received.filter {
                        it.id !in existingIds
                    }

                    message = "New remote command received"
                }
            }.onFailure {
                message = "Command check failed: ${it.message}"
            }

            delay(15_000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp)
            .statusBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Nexus Agent",
            style = MaterialTheme.typography.headlineSmall
        )

        Text("Device: ${DeviceInfo.model()}")
        Text("Battery: ${status.battery ?: "?"}%")
        Text("Storage free: ${status.freeMb} MB")
        Text(message)

        HorizontalDivider()

        Text(
            "Remote Commands",
            style = MaterialTheme.typography.titleMedium
        )

        Text(
            "Received commands require your review. " +
                "No phone action is executed automatically."
        )

        if (commands.isEmpty()) {
            Text("No commands waiting.")
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(
                    commands,
                    key = { it.id }
                ) { command ->

                    Card(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Command: ${command.command}")
                            Text("Command ID: ${command.id}")

                            Text(
                                "This action is not enabled yet."
                            )

                            Button(
                                enabled = busyCommandId != command.id,
                                onClick = {
                                    scope.launch {
                                        busyCommandId = command.id

                                        Api.reportCommand(
                                            store.serverUrl,
                                            store.token,
                                            command.id,
                                            false,
                                            "Rejected by device user"
                                        ).onSuccess {
                                            commands = commands.filter {
                                                it.id != command.id
                                            }
                                            message = "Command rejected"
                                        }.onFailure {
                                            message =
                                                "Could not reject: ${it.message}"
                                        }

                                        busyCommandId = null
                                    }
                                }
                            ) {
                                Text("Reject command")
                            }
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onUnpair,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Unpair this device")
        }
    }
}
