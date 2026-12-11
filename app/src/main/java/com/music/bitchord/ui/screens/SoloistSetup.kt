/*
 * BitChord Spot, phase S. Soloist's three steps (key, download, sign-in) from
 * Square's SoloistSetup / onboarding (github.com/Lelonio/Square, GPL-3.0),
 * their states and wording, drawn only with the pieces the Spotify page's own
 * setup already uses: SettingsGroup / SettingsRow / RowDivider, SetupStep,
 * SetupActionPill, PillTextField, PrimaryButton, and the Drive page's
 * progress bar. Nothing of Square's look.
 */
package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.playback.soloist.SoloistDownload
import com.music.bitchord.playback.soloist.SoloistEngine
import com.music.bitchord.playback.soloist.SoloistRuntime
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/** Spotify's page for a Soloist key: signed in with the listener's Premium account. */
private const val SOLOIST_KEY_PAGE = "https://developer.spotify.com/dashboard/soloist"

/**
 * Soloist's setup on the Spotify page: the key, the download from Spotify's
 * CDN with its progress, and the sign-in by Connect pairing. Shown only where
 * the APK carries Soloist's runtime (arm64). [numbered] heads it as the third
 * step of the first-run setup.
 */
@Composable
internal fun SoloistSetupSection(numbered: Boolean) {
    val context = LocalContext.current
    if (!remember { SoloistRuntime.isSupported(context) }) return
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val setup by SoloistEngine.setup.collectAsStateWithLifecycle()
    val running by SoloistEngine.state.collectAsStateWithLifecycle()
    val download by SoloistDownload.progress.collectAsStateWithLifecycle()
    val failed by SoloistEngine.failed.collectAsStateWithLifecycle()
    var savedKey by remember { mutableStateOf(SoloistRuntime.key(context)) }
    var installed by remember { mutableStateOf(SoloistRuntime.binary(context).exists()) }
    var keyInput by rememberSaveable { mutableStateOf("") }
    val account = setup.account ?: SoloistEngine.signedInAccount(context)
    val signedIn = account != null
    val downloading = download is SoloistDownload.Progress.Running

    LaunchedEffect(download) {
        if (download is SoloistDownload.Progress.Done) installed = SoloistRuntime.binary(context).exists()
    }
    // The sign-in needs Soloist up, announcing itself on the network; signed
    // in already, it is up for the first song.
    LaunchedEffect(savedKey, installed) {
        if (savedKey.isNotEmpty() && installed) SoloistEngine.startIfPossible(context)
    }
    val saveKey: () -> Unit = {
        if (keyInput.isNotBlank()) {
            SoloistRuntime.setKey(context, keyInput)
            savedKey = SoloistRuntime.key(context)
            keyInput = ""
            // A key changed under a running Soloist is read at its next start.
            if (running.running) thread(name = "soloist-restart") { SoloistEngine.restart(context) }
        }
    }
    val fetch: () -> Unit = { scope.launch { SoloistDownload.fetch(context, force = true) } }
    val spinner: @Composable () -> Unit = {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
    }
    val tick: @Composable () -> Unit = { DoneMark() }

    Column {
        // Step 1: the key.
        SettingsGroup(
            header = stringResource(if (numbered) R.string.spotify_soloist_header_step else R.string.spotify_soloist_header),
            footer = stringResource(R.string.spotify_soloist_intro),
        ) {
            SettingsRow(
                icon = SfIcons.Language,
                title = stringResource(R.string.spotify_soloist_open_key_page),
                subtitle = stringResource(R.string.spotify_soloist_key_host),
                onClick = { runCatching { uriHandler.openUri(SOLOIST_KEY_PAGE) } },
            )
            RowDivider()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                SetupStep(1, stringResource(R.string.spotify_soloist_step_login))
                Spacer(Modifier.height(12.dp))
                SetupStep(2, stringResource(R.string.spotify_soloist_step_create))
                Spacer(Modifier.height(12.dp))
                SetupStep(3, stringResource(R.string.spotify_soloist_step_paste))
            }
            if (savedKey.isNotEmpty()) {
                RowDivider()
                SettingsRow(
                    icon = SfIcons.Key,
                    title = stringResource(R.string.spotify_soloist_key_saved),
                    subtitle = maskKey(savedKey),
                    trailing = {
                        SetupActionPill(stringResource(R.string.spotify_setup_change)) {
                            thread(name = "soloist-stop") { SoloistEngine.stop() }
                            SoloistRuntime.setKey(context, "")
                            savedKey = ""
                        }
                    },
                )
            }
        }
        if (savedKey.isEmpty()) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp)) {
                PillTextField(
                    value = keyInput,
                    onValueChange = { typed -> keyInput = typed.trim() },
                    placeholder = stringResource(R.string.spotify_soloist_key_hint),
                    isPassword = true,
                    container = MaterialTheme.colorScheme.surfaceVariant,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { saveKey() }),
                )
                Spacer(Modifier.height(16.dp))
                PrimaryButton(
                    text = stringResource(R.string.spotify_soloist_save_key),
                    enabled = keyInput.isNotBlank(),
                    onClick = saveKey,
                )
            }
        }

        // Step 2: Soloist itself, from Spotify's CDN.
        SettingsGroup(footer = stringResource(R.string.spotify_soloist_download_note)) {
            val status = when (val now = download) {
                is SoloistDownload.Progress.Running -> now.fraction
                    ?.let { stringResource(R.string.spotify_soloist_downloading_percent, (it * 100).toInt()) }
                    ?: stringResource(R.string.spotify_soloist_downloading)
                is SoloistDownload.Progress.Failed -> stringResource(R.string.spotify_soloist_download_failed, now.message)
                else -> when {
                    !installed -> null
                    setup.expiresInDays != null -> stringResource(R.string.spotify_soloist_expires, setup.expiresInDays ?: 0)
                    else -> stringResource(R.string.spotify_soloist_check_update)
                }
            }
            SettingsRow(
                icon = SfIcons.Download,
                title = stringResource(if (installed) R.string.spotify_soloist_downloaded else R.string.spotify_soloist_download),
                subtitle = status,
                enabled = !downloading,
                onClick = fetch,
                trailing = when {
                    downloading -> spinner
                    installed -> tick
                    else -> null
                },
            )
            (download as? SoloistDownload.Progress.Running)?.let { now ->
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                    DriveProgressBar(now.fraction)
                }
            }
        }

        // Step 3: the sign-in, by picking Soloist in a Spotify app.
        SettingsGroup(footer = stringResource(R.string.spotify_soloist_sign_in_note)) {
            val ready = savedKey.isNotEmpty() && installed
            when {
                failed != null && ready -> SettingsRow(
                    icon = SfIcons.Warning,
                    title = stringResource(R.string.spotify_soloist_sign_in),
                    subtitle = stringResource(R.string.spotify_soloist_failed),
                    onClick = {
                        SoloistEngine.retry(context)
                        SoloistEngine.startIfPossible(context)
                    },
                )
                setup.launchFailed && !signedIn && ready -> SettingsRow(
                    icon = SfIcons.Warning,
                    title = stringResource(R.string.spotify_soloist_sign_in),
                    subtitle = stringResource(R.string.spotify_soloist_launch_failed),
                    onClick = { SoloistEngine.start(context) },
                )
                else -> SettingsRow(
                    icon = SfIcons.Wifi,
                    title = if (signedIn) {
                        stringResource(R.string.spotify_soloist_signed_in, account ?: "Spotify")
                    } else {
                        stringResource(R.string.spotify_soloist_sign_in)
                    },
                    subtitle = when {
                        signedIn -> null
                        !ready -> stringResource(R.string.spotify_soloist_sign_in_wait)
                        else -> stringResource(R.string.spotify_soloist_sign_in_pair, SoloistEngine.deviceName(context))
                    },
                    enabled = ready || signedIn,
                    trailing = when {
                        signedIn -> tick
                        ready && running.running -> spinner
                        else -> null
                    },
                )
            }
            setup.error?.takeIf { !signedIn && ready }?.let { said ->
                Text(
                    text = stringResource(R.string.spotify_soloist_error, said),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                )
            }
        }
    }
}

/** The tick the Spotify page shows on a finished step. */
@Composable
private fun DoneMark() {
    Icon(
        SfIcons.Check,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
    )
}

/** Enough of a key to recognise it, not to copy it. */
private fun maskKey(key: String): String =
    if (key.length <= 8) "••••" else key.take(4) + "…" + key.takeLast(4)
