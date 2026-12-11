package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.auth.SpotifyAuth
import com.music.bitchord.auth.SpotifyStreamingAuth
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.spotify_logo
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.icons.SfIcons
import org.jetbrains.compose.resources.painterResource

/**
 * The Spotify account page, and the guided first-run setup behind it.
 *
 * Signed in (the Web API with the user's own Client ID, and playback as
 * librespot's client): the account's name and the way out, as before.
 *
 * Otherwise the three steps Square's onboarding walks through, drawn with
 * BitChord's own pieces (the settings cards, the Wear OS install page's
 * numbered steps, field and button): register a developer app with the
 * loopback Redirect URI, paste its Client ID and confirm in the browser, then
 * sign in once more for playback. Then, optional and also reachable once
 * signed in, Soloist's three steps (key, download, sign-in; SoloistSetup.kt).
 */
@Composable
fun SpotifyAccountScreen(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val session by SpotifyAuth.session.collectAsStateWithLifecycle()
    val status by SpotifyAuth.status.collectAsStateWithLifecycle()
    val streamingSignedIn by SpotifyStreamingAuth.signedIn.collectAsStateWithLifecycle()
    val streamingStatus by SpotifyStreamingAuth.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var clientIdInput by rememberSaveable { mutableStateOf(SpotifyAuth.prefillClientId) }
    val signedIn = session
    val working = status == SpotifyAuth.Status.Working || streamingStatus == SpotifyAuth.Status.Working
    val connect: () -> Unit = {
        if (clientIdInput.isNotBlank() && status != SpotifyAuth.Status.Working) {
            SpotifyAuth.connect(context, clientIdInput)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 14.dp),
            ) {
                Icon(
                    painter = painterResource(Res.drawable.spotify_logo),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(38.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.spotify),
                    style = MaterialTheme.typography.displayLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
        if (signedIn != null && streamingSignedIn) {
            item {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    Text(
                        text = stringResource(R.string.spotify_signed_in_as),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = signedIn.displayName ?: signedIn.userId ?: stringResource(R.string.connected),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(onClick = { SpotifyAuth.signOut() }) {
                        Text(stringResource(R.string.sign_out))
                    }
                }
            }
            // Spotify's own player, Soloist (phase S): optional, any time.
            item { SoloistSetupSection(numbered = false) }
        } else {
            item {
                Text(
                    text = stringResource(R.string.spotify_setup_intro),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            if (signedIn == null) {
                // Step 1: the developer app, with the exact strings to type made copyable.
                item {
                    SettingsGroup(
                        header = stringResource(R.string.spotify_setup_app_header),
                        footer = stringResource(R.string.spotify_setup_secret_note),
                    ) {
                        SettingsRow(
                            icon = SfIcons.Language,
                            title = stringResource(R.string.spotify_setup_open_dashboard),
                            subtitle = stringResource(R.string.spotify_setup_dashboard_host),
                            onClick = { runCatching { uriHandler.openUri(SpotifyAuth.DASHBOARD_URL) } },
                        )
                        RowDivider()
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                            SetupStep(1, stringResource(R.string.spotify_setup_step_login))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(2, stringResource(R.string.spotify_setup_step_create))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(3, stringResource(R.string.spotify_setup_step_names))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(4, stringResource(R.string.spotify_setup_step_redirect))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(5, stringResource(R.string.spotify_setup_step_api))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(6, stringResource(R.string.spotify_setup_step_save))
                            Spacer(Modifier.height(12.dp))
                            SetupStep(7, stringResource(R.string.spotify_setup_step_client_id))
                        }
                        RowDivider()
                        SettingsRow(
                            icon = SfIcons.ContentCopy,
                            title = SpotifyAuth.REDIRECT_URI,
                            subtitle = stringResource(R.string.spotify_setup_redirect_label),
                            trailing = {
                                SetupActionPill(stringResource(R.string.spotify_setup_copy)) {
                                    clipboard.setText(AnnotatedString(SpotifyAuth.REDIRECT_URI))
                                }
                            },
                        )
                    }
                }
                // Then the Client ID and Spotify's consent page in the browser,
                // laid out as the Wear OS install page lays out its code field.
                item {
                    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 22.dp)) {
                        PillTextField(
                            value = clientIdInput,
                            onValueChange = { typed -> clientIdInput = typed.trim() },
                            placeholder = stringResource(R.string.spotify_setup_client_id_hint),
                            enabled = status != SpotifyAuth.Status.Working,
                            container = MaterialTheme.colorScheme.surfaceVariant,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Ascii,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { connect() }),
                        )
                        Spacer(Modifier.height(16.dp))
                        PrimaryButton(
                            text = stringResource(R.string.spotify_setup_connect),
                            enabled = clientIdInput.isNotBlank() && status != SpotifyAuth.Status.Working,
                            onClick = connect,
                        )
                        Text(
                            text = stringResource(R.string.spotify_setup_connect_note),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
                        )
                    }
                }
            } else {
                // Step 1 done: the Client ID in use, and a way to swap it.
                item {
                    SettingsGroup(header = stringResource(R.string.spotify_setup_app_header)) {
                        SettingsRow(
                            icon = SfIcons.Key,
                            title = stringResource(R.string.spotify_setup_client_id_linked),
                            subtitle = signedIn.displayName ?: maskClientId(SpotifyAuth.clientId.value),
                            trailing = {
                                SetupActionPill(stringResource(R.string.spotify_setup_change)) {
                                    SpotifyAuth.forgetClientId()
                                    clientIdInput = SpotifyAuth.prefillClientId
                                }
                            },
                        )
                    }
                }
            }
            // Step 2: the sign-in librespot plays with.
            item {
                SettingsGroup(
                    header = stringResource(R.string.spotify_setup_playback_header),
                    footer = stringResource(R.string.spotify_setup_playback_body),
                ) {
                    if (streamingSignedIn) {
                        SettingsRow(
                            iconPainter = painterResource(Res.drawable.spotify_logo),
                            title = stringResource(R.string.spotify_setup_playback_done),
                            trailing = {
                                Icon(
                                    SfIcons.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            },
                        )
                    } else {
                        SettingsRow(
                            iconPainter = painterResource(Res.drawable.spotify_logo),
                            title = stringResource(R.string.spotify_setup_playback_button),
                            enabled = !working,
                            onClick = { SpotifyStreamingAuth.signIn(context) },
                        )
                    }
                }
            }
            // Step 3, optional: Spotify's own player, Soloist (phase S).
            item { SoloistSetupSection(numbered = true) }
        }
        if (working) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.spotify_setup_waiting),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        listOf(status, streamingStatus).filterIsInstance<SpotifyAuth.Status.Failed>().forEach { failed ->
            item {
                Text(
                    text = failed.message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

/** Enough of a Client ID to recognise it, not to copy it. */
private fun maskClientId(id: String): String =
    if (id.length <= 8) id else id.take(4) + "…" + id.takeLast(4)
