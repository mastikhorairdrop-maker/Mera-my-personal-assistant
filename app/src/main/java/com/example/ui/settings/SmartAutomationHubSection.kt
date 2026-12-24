package com.example.ui.settings

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.accessibility.MayaAccessibilityService
import com.example.automation.AdSkipperManager
import com.example.automation.GamePlayerAgent
import com.example.calling.MayaCallManager
import com.example.calling.QuickContact
import com.example.security.VoiceLockManager
import com.example.settings.UserSettingsManager

@Composable
fun SmartAutomationHubSection() {
    val context = LocalContext.current

    // Feature 1: AdGuard Mode / Ad Auto-Skipper state
    LaunchedEffect(Unit) {
        AdSkipperManager.init(context)
    }
    val adSkipEnabled by AdSkipperManager.isAdGuardActive.collectAsStateWithLifecycle()
    val skippedCount by AdSkipperManager.skippedCount.collectAsStateWithLifecycle()
    val adStatusText by AdSkipperManager.statusText.collectAsStateWithLifecycle()

    // Feature 2: Smart Game AI state
    val gameState by GamePlayerAgent.state.collectAsStateWithLifecycle()

    // Feature 3: Custom Voice Lock Password state
    var voiceLockEnabled by remember { mutableStateOf(UserSettingsManager.getVoiceLockEnabled(context)) }
    var passphraseInput by remember { mutableStateOf(UserSettingsManager.getVoiceLockPassphrase(context)) }
    val voiceLockStatus by VoiceLockManager.lastStatus.collectAsStateWithLifecycle()

    // Feature 4: Smart Calling & AI Auto-Answer state
    var aiAutoAnswer by remember { mutableStateOf(UserSettingsManager.getAiCallAutoAnswerEnabled(context)) }
    var answerDelaySec by remember { mutableIntStateOf(UserSettingsManager.getAiCallAnswerDelaySec(context)) }
    var greetingInput by remember { mutableStateOf(UserSettingsManager.getAiCallGreeting(context)) }
    var hasCallAnswerPerm by remember { mutableStateOf(MayaCallManager.hasAnswerCallPermission(context)) }
    var dialQuery by remember { mutableStateOf("") }
    var matchingContacts by remember { mutableStateOf<List<QuickContact>>(emptyList()) }
    val callLogs by MayaCallManager.callLogs.collectAsStateWithLifecycle()
    val activeCallState by MayaCallManager.callState.collectAsStateWithLifecycle()

    val callPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasCallAnswerPerm = MayaCallManager.hasAnswerCallPermission(context)
        if (hasCallAnswerPerm) {
            Toast.makeText(context, "Call Auto-Answer अनुमति मिल गई! ✓", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "कॉल उठाने के लिए अनुमति आवश्यक है", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(dialQuery) {
        matchingContacts = if (dialQuery.length >= 2) {
            MayaCallManager.searchContacts(context, dialQuery, limit = 5)
        } else {
            emptyList()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. ADGUARD MODE (FULL-SCREEN AD AUTO-SKIPPER)
        SectionHeader(
            title = "ADGUARD MODE",
            subtitle = "बोलें: 'AdGuard मोड चालू करो' → फुल-स्क्रीन ऐड तुरंत ऑटो-स्किप"
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF140F27)),
            border = BorderStroke(1.dp, if (adSkipEnabled) Color(0xFF00E5FF) else Color(0xFF381E72)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Shield,
                                contentDescription = "AdGuard Mode",
                                tint = if (adSkipEnabled) Color(0xFF00E5FF) else Color(0xFF94A3B8),
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                "AdGuard Mode (Auto-Skip Ads)",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            "$adStatusText • Skipped: $skippedCount",
                            color = if (adSkipEnabled) Color(0xFF4ADE80) else Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = adSkipEnabled,
                        onCheckedChange = { enable ->
                            if (enable) {
                                AdSkipperManager.activateAdGuardMode(context, scanNow = false)
                            } else {
                                AdSkipperManager.deactivateAdGuardMode(context)
                            }
                        },
                        modifier = Modifier.testTag("ad_auto_skip_toggle"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Color(0xFF00B8D4)
                        )
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    "सुरक्षा: GET / Install / Google Play बटन को कभी टच नहीं करता; सिर्फ़ क्लोज़ (×) या 'Not interested' पर क्लिक करता है।",
                    color = Color(0xFF64748B),
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        if (!MayaAccessibilityService.isAccessibilityPermissionGranted(context)) {
                            Toast.makeText(context, "पहले Accessibility Service चालू करें", Toast.LENGTH_LONG).show()
                            MayaAccessibilityService.openAccessibilitySettings(context)
                        } else {
                            AdSkipperManager.startManualSkipWatch(context) { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                            Toast.makeText(context, "ऐड क्लोज़ (×) स्कैन शुरू हुआ...", Toast.LENGTH_SHORT).show()
                        }
                    },
                    border = BorderStroke(1.dp, Color(0xFF00E5FF)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("test_skip_ad_button")
                ) {
                    Icon(Icons.Default.SkipNext, contentDescription = null, tint = Color(0xFF00E5FF), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Scan & Skip Current Ad", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                }
            }
        }

        // 2. SMART GAME-PLAYING AI BRAIN (SUBWAY SURFERS)
        SectionHeader(
            title = "SMART GAME-PLAYING AI",
            subtitle = "रियल-टाइम 3-लेन विज़न से ऑब्स्टेकल, ट्रेन और ऐड पहचानना"
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF140F27)),
            border = BorderStroke(1.dp, if (gameState.isRunning) Color(0xFF00E676) else Color(0xFF381E72)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.SportsEsports,
                        contentDescription = "Smart Game AI",
                        tint = if (gameState.isRunning) Color(0xFF00E676) else Color(0xFFC084FC),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "${gameState.gameName} Vision Bot",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            if (gameState.isRunning) {
                                "Lane ${gameState.currentLane.label} • ${gameState.lastAction.label} • ${gameState.dodgesCount} dodges • ${gameState.elapsedSeconds}s"
                            } else {
                                "Lane tracking + jump/roll balancing (no single-side spam!)"
                            },
                            color = if (gameState.isRunning) Color(0xFF4ADE80) else Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (!MayaAccessibilityService.isAccessibilityPermissionGranted(context)) {
                                Toast.makeText(context, "पहले Accessibility Service चालू करें", Toast.LENGTH_LONG).show()
                                MayaAccessibilityService.openAccessibilitySettings(context)
                            } else {
                                GamePlayerAgent.start(context, "Subway Surfers", launchIfInstalled = true)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7E22CE)),
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("start_game_ai_button")
                    ) {
                        Text("Play Subway", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    if (gameState.isRunning) {
                        OutlinedButton(
                            onClick = { GamePlayerAgent.stop() },
                            border = BorderStroke(1.dp, Color(0xFFFF5252)),
                            modifier = Modifier
                                .weight(0.7f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("stop_game_ai_button")
                        ) {
                            Text("Stop", color = Color(0xFFFF8A80), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // 3. CUSTOM VOICE LOCK PASSWORD ("आबरा का डाबरा")
        SectionHeader(
            title = "VOICE LOCK PASSWORD",
            subtitle = "पहले 'फोन अनलॉक करो' बोलें → फिर सीक्रेट पासवर्ड बोलकर खोलें"
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF140F27)),
            border = BorderStroke(1.dp, Color(0xFF381E72)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Require Secret Voice Password",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            if (voiceLockStatus.isNotBlank()) voiceLockStatus else "हिंदी और हिंग्लिश दोनों में स्मार्ट मैचिंग",
                            color = Color(0xFFC084FC),
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = voiceLockEnabled,
                        onCheckedChange = {
                            voiceLockEnabled = it
                            UserSettingsManager.setVoiceLockEnabled(context, it)
                        },
                        modifier = Modifier.testTag("voice_lock_enabled_toggle"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Color(0xFFA855F7)
                        )
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = passphraseInput,
                        onValueChange = { passphraseInput = it },
                        label = { Text("Secret Passphrase", color = Color(0xFFA594C8)) },
                        placeholder = { Text("आबरा का डाबरा", color = Color.Gray) },
                        singleLine = true,
                        colors = defaultTextFieldColors(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("voice_lock_passphrase_input")
                    )
                    Button(
                        onClick = {
                            UserSettingsManager.setVoiceLockPassphrase(context, passphraseInput)
                            Toast.makeText(context, "वॉइस पासवर्ड सेव हो गया! ✓", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7E22CE)),
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("save_voice_lock_button")
                    ) {
                        Text("Save")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val prompt = VoiceLockManager.beginPassphraseChallenge(context)
                        Toast.makeText(context, prompt, Toast.LENGTH_LONG).show()
                    },
                    border = BorderStroke(1.dp, Color(0xFFC084FC)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("test_voice_lock_button")
                ) {
                    Icon(Icons.Default.Mic, contentDescription = null, tint = Color(0xFFC084FC), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Test Two-Step Voice Unlock", color = Color(0xFFC084FC), fontWeight = FontWeight.Bold)
                }
            }
        }

        // 4. SMART OUTGOING CALLING & INCOMING CALL AI AUTO-ANSWER
        SectionHeader(
            title = "SMART CALL & AI AUTO-ANSWER",
            subtitle = "डायरेक्ट कॉल लगाएं या AI से आने वाली कॉल उठवाकर बात करवाएं"
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF140F27)),
            border = BorderStroke(1.dp, Color(0xFF381E72)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "AI Auto-Answer Incoming Calls",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            "स्टेटस: ${activeCallState.name} • स्पीकर पर बात + ट्रांसक्रिप्ट सेव",
                            color = Color(0xFF94A3B8),
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = aiAutoAnswer,
                        onCheckedChange = { enable ->
                            if (enable && !hasCallAnswerPerm) {
                                val perms = mutableListOf(
                                    Manifest.permission.READ_PHONE_STATE,
                                    Manifest.permission.CALL_PHONE,
                                    Manifest.permission.READ_CONTACTS
                                )
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    perms.add(Manifest.permission.ANSWER_PHONE_CALLS)
                                    perms.add(Manifest.permission.READ_CALL_LOG)
                                }
                                callPermissionLauncher.launch(perms.toTypedArray())
                            }
                            aiAutoAnswer = enable
                            UserSettingsManager.setAiCallAutoAnswerEnabled(context, enable)
                        },
                        modifier = Modifier.testTag("ai_call_auto_answer_toggle"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Color(0xFF10B981)
                        )
                    )
                }

                if (!hasCallAnswerPerm) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            val perms = mutableListOf(
                                Manifest.permission.READ_PHONE_STATE,
                                Manifest.permission.CALL_PHONE
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                perms.add(Manifest.permission.ANSWER_PHONE_CALLS)
                                perms.add(Manifest.permission.READ_CALL_LOG)
                            }
                            callPermissionLauncher.launch(perms.toTypedArray())
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEA580C)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("grant_call_answer_permission_button")
                    ) {
                        Text("Grant Answer Phone Calls Permission", fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    "Auto-Answer Delay: ${answerDelaySec}s",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Slider(
                    value = answerDelaySec.toFloat(),
                    onValueChange = {
                        answerDelaySec = it.toInt()
                        UserSettingsManager.setAiCallAnswerDelaySec(context, it.toInt())
                    },
                    valueRange = 2f..12f,
                    steps = 9,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF10B981),
                        activeTrackColor = Color(0xFF10B981)
                    )
                )

                OutlinedTextField(
                    value = greetingInput,
                    onValueChange = { greetingInput = it },
                    label = { Text("AI Call Greeting ({name} supported)", color = Color(0xFFA594C8)) },
                    minLines = 2,
                    colors = defaultTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Button(
                    onClick = {
                        UserSettingsManager.setAiCallGreeting(context, greetingInput)
                        Toast.makeText(context, "कॉल ग्रीटिंग सेव हो गई! ✓", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF059669)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("save_call_greeting_button")
                ) {
                    Text("Save AI Greeting")
                }

                HorizontalDivider(
                    color = Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.padding(vertical = 12.dp)
                )

                // Quick Outgoing Dialer / Contact Search
                Text(
                    "Quick Outgoing Call (नाम या नंबर से कॉल)",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = dialQuery,
                        onValueChange = { dialQuery = it },
                        placeholder = { Text("Contact name or number", color = Color.Gray) },
                        singleLine = true,
                        colors = defaultTextFieldColors(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_call_input")
                    )
                    Button(
                        onClick = {
                            val (_, msg) = MayaCallManager.placeOutgoingCall(context, dialQuery)
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB)),
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("quick_call_button")
                    ) {
                        Icon(Icons.Default.Call, contentDescription = "Call", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Call")
                    }
                }

                if (matchingContacts.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        matchingContacts.forEach { contact ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF1E1738),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .clickable {
                                        val (_, msg) = MayaCallManager.placeOutgoingCall(context, contact.number)
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(contact.name, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                        Text(contact.number, color = Color(0xFF94A3B8), fontSize = 11.sp)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .background(Color(0xFF10B981), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.Call, contentDescription = "Call ${contact.name}", tint = Color.White, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                if (callLogs.isNotEmpty()) {
                    HorizontalDivider(
                        color = Color.White.copy(alpha = 0.08f),
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Recent AI & Outgoing Call Notes",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        TextButton(onClick = { MayaCallManager.clearLogs(context) }) {
                            Text("Clear", color = Color(0xFFFF8A80), fontSize = 12.sp)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        callLogs.take(5).forEach { entry ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF0F172A),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            "${entry.callerName} (${entry.direction})",
                                            color = if (entry.direction == "AI_ANSWERED") Color(0xFF4ADE80) else Color(0xFF60A5FA),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 12.sp
                                        )
                                        Text(entry.timestamp, color = Color.Gray, fontSize = 10.sp)
                                    }
                                    if (entry.transcript.isNotBlank()) {
                                        Text(
                                            entry.transcript,
                                            color = Color(0xFFCBD5E1),
                                            fontSize = 11.sp,
                                            maxLines = 4,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(top = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
