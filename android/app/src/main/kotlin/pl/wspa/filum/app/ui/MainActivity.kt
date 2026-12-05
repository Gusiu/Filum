package pl.wspa.filum.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import pl.wspa.filum.app.FilumApplication

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as FilumApplication).container

        setContent {
            MaterialTheme {
                val model: MainViewModel = viewModel(factory = MainViewModel.Factory(container))
                val state by model.state.collectAsState()
                val log by model.log.collectAsState()
                val activity by model.activity.collectAsState()
                val stopOffer by model.stopOffer.collectAsState()
                val excluded by model.excluded.collectAsState()

                // Full storage access is granted in the system settings, outside the
                // application, so its state has to be re-read on every return - not only
                // when the screen is first composed, which a return from settings is not.
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }

                Scaffold { insets ->
                    Box(Modifier.padding(insets)) {
                        when (state.screen) {
                            Screen.PAIRING -> PairingScreen(
                                state = state,
                                onPair = model::pair,
                            )

                            Screen.HOME -> HomeScreen(
                                state = state,
                                activity = activity,
                                stopOffer = stopOffer,
                                onSyncNow = model::syncNow,
                                onStop = model::stopSync,
                                onVerify = model::verify,
                                onMassChangeSeen = model::acknowledgeMassChange,
                                onScheduleChange = model::setSchedule,
                                onIntegrityPolicyChange = model::setIntegrityPolicy,
                                onOpenLog = { model.show(Screen.LOG) },
                                onOpenFolders = model::openFolders,
                                onRequestStorageAccess = ::openStorageAccessSettings,
                                onUnpair = model::unpair,
                            )

                            Screen.LOG -> LogScreen(
                                events = log,
                                onBack = { model.show(Screen.HOME) },
                            )

                            Screen.FOLDERS -> FoldersScreen(
                                folder = state.folder,
                                loading = state.foldersLoading,
                                excluded = excluded,
                                onOpen = model::openFolder,
                                onUp = model::openParentFolder,
                                onToggle = model::setExcluded,
                                onBack = { model.show(Screen.HOME) },
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * MANAGE_EXTERNAL_STORAGE is not an ordinary runtime permission - the user grants it on a
     * separate system settings screen (ADR-013).
     */
    private fun openStorageAccessSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }
            .onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }
}
