package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class MayaAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MayaAccessibility"
        var instance: MayaAccessibilityService? = null

        // WhatsApp flags
        var shouldAutoClickWhatsApp = false
        var targetWhatsAppMessage: String? = null

        var shouldSearchAndSendWhatsApp = false
        var targetWhatsAppContact: String? = null

        // Gemini flags
        var shouldPasteGeminiPrompt = false
        var targetGeminiPrompt: String? = null

        // Instagram flags
        var shouldAutoClickInstagram = false
        var targetInstagramUser: String? = null
        var targetInstagramMessage: String? = null
        private var instagramSearchTyped = false

        // YouTube flags
        var shouldAutoClickYouTube = false

        // Play Store & AI Studio flags
        var shouldAutoClickPlayStoreInstall = false
        var shouldPasteAiStudioPrompt = false
        var targetAiStudioPrompt: String? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        fun isServiceRunning(): Boolean = instance != null

        fun isAccessibilityPermissionGranted(context: android.content.Context): Boolean {
            if (instance != null) return true
            return try {
                val enabledServices = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                val expectedPkg = context.packageName
                enabledServices.contains(expectedPkg)
            } catch (e: Exception) {
                false
            }
        }

        fun openAccessibilitySettings(context: android.content.Context) {
            try {
                val intent = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Could not open accessibility settings", e)
            }
        }

        fun lockScreenDirectly(context: android.content.Context): Boolean {
            val inst = instance
            if (inst != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return try {
                    inst.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } catch (e: Exception) {
                    Log.e(TAG, "Error performing lock screen global action", e)
                    false
                }
            }
            return false
        }

        fun unlockScreenDirectly(context: android.content.Context, pin: String? = null): Boolean {
            val inst = instance
            try {
                // 1. Wake up the display
                val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
                if (pm != null && !pm.isInteractive) {
                    @Suppress("DEPRECATION")
                    val wakeLock = pm.newWakeLock(
                        android.os.PowerManager.FULL_WAKE_LOCK or
                                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                                android.os.PowerManager.ON_AFTER_RELEASE,
                        "Maya:VoiceUnlock"
                    )
                    wakeLock.acquire(4000L)
                }

                // 2. Dismiss Keyguard swipe lock
                val km = context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && context is android.app.Activity) {
                    km?.requestDismissKeyguard(context, null)
                }

                // 3. Perform swipe-up gesture on lockscreen
                if (inst != null) {
                    val dm = context.resources.displayMetrics
                    val width = dm.widthPixels.toFloat()
                    val height = dm.heightPixels.toFloat()
                    val swipePath = Path().apply {
                        moveTo(width / 2f, height * 0.85f)
                        lineTo(width / 2f, height * 0.18f)
                    }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(swipePath, 50, 320))
                        .build()
                    inst.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            super.onCompleted(gestureDescription)
                            if (!pin.isNullOrBlank()) {
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                    for (char in pin) {
                                        clickTextOnScreen(char.toString())
                                    }
                                }, 350L)
                            }
                        }
                    }, null)
                }
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Error in unlockScreenDirectly", e)
                return false
            }
        }

        fun dispatchGestureClick(x: Float, y: Float): Boolean {
            val inst = instance ?: return false
            if (x <= 0f || y <= 0f) return false
            return try {
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo(x + 2f, y + 2f)
                }
                val builder = GestureDescription.Builder()
                builder.addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                inst.dispatchGesture(builder.build(), null, null)
            } catch (e: Exception) {
                Log.e(TAG, "Error dispatching gesture click", e)
                false
            }
        }

        fun scrollReelsNext(): Boolean {
            val inst = instance ?: return false
            val dm = inst.resources.displayMetrics
            val startX = dm.widthPixels * 0.5f
            val startY = dm.heightPixels * 0.75f
            val endY = dm.heightPixels * 0.25f
            return try {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(startX, endY)
                }
                val builder = GestureDescription.Builder()
                builder.addStroke(GestureDescription.StrokeDescription(path, 0, 250))
                inst.dispatchGesture(builder.build(), null, null)
            } catch (e: Exception) {
                Log.e(TAG, "Error scrolling reels", e)
                false
            }
        }

        fun clickTextOnScreen(text: String): Boolean {
            val inst = instance ?: return false
            val root = inst.rootInActiveWindow ?: return false
            return try {
                val nodes = root.findAccessibilityNodeInfosByText(text)
                for (node in nodes) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (!bounds.isEmpty) {
                        val x = bounds.centerX().toFloat()
                        val y = bounds.centerY().toFloat()
                        if (dispatchGestureClick(x, y)) return true
                    }
                    if (inst.performSafeClick(node)) return true
                }
                false
            } catch (e: Exception) {
                Log.e(TAG, "Error clicking text on screen", e)
                false
            }
        }

        fun startWhatsAppSendWatcher(message: String) {
            shouldAutoClickWhatsApp = true
            targetWhatsAppMessage = message
            scheduleWhatsAppSendRetry(0)
            mainHandler.postDelayed({ shouldAutoClickWhatsApp = false }, 20000)
        }

        fun startWhatsAppSearchAndSend(contact: String, message: String) {
            shouldSearchAndSendWhatsApp = true
            targetWhatsAppContact = contact
            targetWhatsAppMessage = message
            scheduleWhatsAppSearchRetry(0)
            mainHandler.postDelayed({ shouldSearchAndSendWhatsApp = false }, 25000)
        }

        fun startGeminiPromptPaster(prompt: String) {
            shouldPasteGeminiPrompt = true
            targetGeminiPrompt = prompt
            scheduleGeminiPromptRetry(0)
            mainHandler.postDelayed({ shouldPasteGeminiPrompt = false }, 20000)
        }

        fun startInstagramSendWatcher(username: String, message: String) {
            shouldAutoClickInstagram = true
            targetInstagramUser = username
            targetInstagramMessage = message
            instagramSearchTyped = false
            scheduleInstagramSendRetry(0)
            mainHandler.postDelayed({ shouldAutoClickInstagram = false }, 28000)
        }

        fun startPlayStoreInstallWatcher() {
            shouldAutoClickPlayStoreInstall = true
            schedulePlayStoreInstallRetry(0)
            mainHandler.postDelayed({ shouldAutoClickPlayStoreInstall = false }, 20000)
        }

        fun startAiStudioPromptPaster(prompt: String) {
            shouldPasteAiStudioPrompt = true
            targetAiStudioPrompt = prompt
            scheduleAiStudioPromptRetry(0)
            mainHandler.postDelayed({ shouldPasteAiStudioPrompt = false }, 22000)
        }

        private fun findWhatsAppEntryBox(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val ids = listOf(
                "com.whatsapp:id/entry",
                "com.whatsapp:id/conversation_text_entry",
                "com.whatsapp:id/input_text",
                "com.whatsapp.w4b:id/entry",
                "com.whatsapp.w4b:id/conversation_text_entry"
            )
            for (id in ids) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                if (nodes.isNotEmpty()) return nodes[0]
            }
            // Fallback: find bottom-most editable node (ignore top search bars)
            val allEditables = mutableListOf<AccessibilityNodeInfo>()
            collectEditableNodes(root, allEditables)
            return allEditables.firstOrNull { node ->
                val b = Rect()
                node.getBoundsInScreen(b)
                val resName = node.viewIdResourceName?.lowercase() ?: ""
                !resName.contains("search") && b.top > 350
            }
        }

        private fun collectEditableNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
            if (node.isEditable) out.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectEditableNodes(child, out)
            }
        }

        private fun scheduleWhatsAppSendRetry(attempt: Int) {
            if (!shouldAutoClickWhatsApp || attempt > 45) return
            mainHandler.postDelayed({
                val inst = instance
                if (inst != null && shouldAutoClickWhatsApp) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            val msg = targetWhatsAppMessage ?: "हाय"
                            val entryBox = findWhatsAppEntryBox(root)

                            if (entryBox != null) {
                                val currentText = entryBox.text?.toString() ?: ""
                                val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    entryBox.hintText?.toString() ?: ""
                                } else ""
                                val isEmptyOrHint = currentText.isBlank() || currentText.equals(hintText, ignoreCase = true) ||
                                    currentText.equals("Message", ignoreCase = true) || currentText.equals("मैसेज", ignoreCase = true)

                                if (isEmptyOrHint) {
                                    entryBox.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                                    val args = Bundle().apply {
                                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, msg)
                                    }
                                    val setOk = entryBox.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

                                    // Only paste via clipboard if ACTION_SET_TEXT did not populate text
                                    if (!setOk || entryBox.text.isNullOrBlank()) {
                                        try {
                                            val clipboard = inst.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            clipboard?.setPrimaryClip(ClipData.newPlainText("WAMsg", msg))
                                            entryBox.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                        } catch (_: Exception) {}
                                    }

                                    // Wait briefly so WhatsApp swaps Voice Mic -> Send Arrow, then click Send!
                                    mainHandler.postDelayed({
                                        val refreshedRoot = inst.rootInActiveWindow ?: return@postDelayed
                                        val refreshedBox = findWhatsAppEntryBox(refreshedRoot)
                                        if (refreshedBox != null && !refreshedBox.text.isNullOrBlank()) {
                                            clickWhatsAppSendAndVerify(inst, refreshedRoot, refreshedBox, attempt)
                                        } else {
                                            scheduleWhatsAppSendRetry(attempt + 1)
                                        }
                                    }, 220)
                                    return@postDelayed
                                } else {
                                    // Message is already typed (e.g., from api.whatsapp.com intent) -> Send now!
                                    clickWhatsAppSendAndVerify(inst, root, entryBox, attempt)
                                    return@postDelayed
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleWhatsAppSendRetry", e)
                    }
                    scheduleWhatsAppSendRetry(attempt + 1)
                }
            }, 300)
        }

        private fun clickWhatsAppSendAndVerify(
            inst: MayaAccessibilityService,
            root: AccessibilityNodeInfo,
            entryBox: AccessibilityNodeInfo,
            attempt: Int
        ) {
            var clicked = inst.searchAndClickSendButton(root, allowVoiceButtonFallback = false)

            if (!clicked) {
                val dm = inst.resources.displayMetrics
                val b = Rect()
                entryBox.getBoundsInScreen(b)
                val sendX = if (b.right > 0 && b.right < dm.widthPixels - 20) {
                    (b.right + (dm.widthPixels - b.right) * 0.55f).coerceIn(b.right + 18f, dm.widthPixels - 18f)
                } else {
                    dm.widthPixels * 0.92f
                }
                val sendY = if (b.centerY() > 0) b.centerY().toFloat() else dm.heightPixels * 0.93f
                clicked = dispatchGestureClick(sendX, sendY)
            }

            if (clicked) {
                Log.d(TAG, "WhatsApp Send clicked on attempt $attempt, verifying delivery...")
                mainHandler.postDelayed({
                    val activeRoot = inst.rootInActiveWindow
                    val currentBox = activeRoot?.let { findWhatsAppEntryBox(it) }
                    val remaining = currentBox?.text?.toString() ?: ""
                    if (currentBox != null && remaining.isBlank()) {
                        Log.d(TAG, "WhatsApp message verified sent!")
                        shouldAutoClickWhatsApp = false
                    } else {
                        scheduleWhatsAppSendRetry(attempt + 1)
                    }
                }, 400)
            } else {
                scheduleWhatsAppSendRetry(attempt + 1)
            }
        }

        private fun buildContactVariants(contact: String): List<String> {
            val variants = linkedSetOf(contact.trim())
            if (contact.contains(" ")) {
                variants.add(contact.trim().split(" ").first())
            }
            val map = mapOf(
                "विकास" to "vikas", "vikas" to "विकास",
                "रितेश" to "ritesh", "ritesh" to "रितेश",
                "अमित" to "amit", "amit" to "अमित",
                "राहुल" to "rahul", "rahul" to "राहुल",
                "राजन" to "rajan", "rajan" to "राजन",
                "संजय" to "sanjay", "sanjay" to "संजय",
                "पापा" to "papa", "papa" to "पापा",
                "मम्मी" to "mummy", "mummy" to "मम्मी",
                "शर्मा" to "sharma", "sharma" to "शर्मा",
                "विश्वकर्मा" to "vishwakarma", "vishwakarma" to "विश्वकर्मा"
            )
            val words = contact.lowercase().split(" ").filter { it.isNotBlank() }
            val alt = words.joinToString(" ") { map[it] ?: it }
            if (alt.isNotBlank()) variants.add(alt)
            words.firstOrNull()?.let { first -> map[first]?.let { variants.add(it) } }
            return variants.toList()
        }

        private fun scheduleWhatsAppSearchRetry(attempt: Int) {
            if (!shouldSearchAndSendWhatsApp || attempt > 40) return
            mainHandler.postDelayed({
                val inst = instance
                if (inst != null && shouldSearchAndSendWhatsApp) {
                    try {
                        val root = inst.rootInActiveWindow
                        val contact = targetWhatsAppContact
                        val message = targetWhatsAppMessage ?: "हाय"

                        if (root != null && !contact.isNullOrBlank()) {
                            // If chat entry box is ALREADY open (and no search input open), jump straight to typing & sending!
                            val existingEntry = findWhatsAppEntryBox(root)
                            val activeSearch = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_input")
                                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_src_text") }
                                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/search_input") }

                            if (existingEntry != null && activeSearch.isEmpty()) {
                                Log.d(TAG, "WhatsApp chat window is open; starting send watcher for '$message'")
                                shouldSearchAndSendWhatsApp = false
                                startWhatsAppSendWatcher(message)
                                return@postDelayed
                            }

                            val contactVariations = buildContactVariants(contact)

                            // If search input is open, ensure text is set and wait for results
                            if (activeSearch.isNotEmpty()) {
                                val input = activeSearch[0]
                                val currentText = input.text?.toString() ?: ""
                                val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) input.hintText?.toString() ?: "" else ""
                                if (currentText.isBlank() || currentText == hintText || !currentText.equals(contact, ignoreCase = true)) {
                                    val args = Bundle().apply {
                                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, contact)
                                    }
                                    input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                    mainHandler.postDelayed({ scheduleWhatsAppSearchRetry(attempt + 1) }, 550)
                                    return@postDelayed
                                }

                                // Pick first matching contact row (MUST NOT be EditText)
                                for (variant in contactVariations) {
                                    val results = root.findAccessibilityNodeInfosByText(variant)
                                    val matchedRow = results.firstOrNull { node ->
                                        val isEditText = node.className?.toString()?.contains("EditText") == true
                                        val b = Rect()
                                        node.getBoundsInScreen(b)
                                        !isEditText && node != input && b.top > 180
                                    }
                                    if (matchedRow != null && inst.performSafeClick(matchedRow)) {
                                        Log.d(TAG, "Clicked WhatsApp search result '$variant'")
                                        // Wait 450ms for chat window to open before stopping search watcher
                                        mainHandler.postDelayed({
                                            val newRoot = inst.rootInActiveWindow
                                            if (newRoot != null && findWhatsAppEntryBox(newRoot) != null) {
                                                shouldSearchAndSendWhatsApp = false
                                                startWhatsAppSendWatcher(message)
                                            } else {
                                                scheduleWhatsAppSearchRetry(attempt + 1)
                                            }
                                        }, 450)
                                        return@postDelayed
                                    }
                                }
                            } else {
                                // Not in search yet: first check visible chat rows (skipping EditTexts)
                                for (variant in contactVariations) {
                                    val directNodes = root.findAccessibilityNodeInfosByText(variant)
                                    val validChatNode = directNodes.firstOrNull { node ->
                                        val isEditText = node.className?.toString()?.contains("EditText") == true
                                        val b = Rect()
                                        node.getBoundsInScreen(b)
                                        val txt = node.text?.toString() ?: ""
                                        !isEditText && b.top > 180 && txt.contains(variant, ignoreCase = true)
                                    }
                                    if (validChatNode != null && inst.performSafeClick(validChatNode)) {
                                        Log.d(TAG, "Clicked visible WhatsApp chat '$variant'")
                                        mainHandler.postDelayed({
                                            val newRoot = inst.rootInActiveWindow
                                            if (newRoot != null && findWhatsAppEntryBox(newRoot) != null) {
                                                shouldSearchAndSendWhatsApp = false
                                                startWhatsAppSendWatcher(message)
                                            } else {
                                                scheduleWhatsAppSearchRetry(attempt + 1)
                                            }
                                        }, 450)
                                        return@postDelayed
                                    }
                                }

                                // Open WhatsApp Search bar
                                val searchButtons = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/menuitem_search")
                                    .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_holder") }
                                    .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/search_bar") }
                                    .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.whatsapp.w4b:id/menuitem_search") }

                                if (searchButtons.isNotEmpty()) {
                                    inst.performSafeClick(searchButtons[0])
                                } else {
                                    val descNodes = root.findAccessibilityNodeInfosByText("Search")
                                        .ifEmpty { root.findAccessibilityNodeInfosByText("खोजें") }
                                        .ifEmpty { root.findAccessibilityNodeInfosByText("Ask Meta AI or Search") }
                                    if (descNodes.isNotEmpty()) {
                                        inst.performSafeClick(descNodes[0])
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleWhatsAppSearchRetry", e)
                    }
                    scheduleWhatsAppSearchRetry(attempt + 1)
                }
            }, 350)
        }

        private fun scheduleGeminiPromptRetry(attempt: Int) {
            if (!shouldPasteGeminiPrompt || attempt > 35) return
            mainHandler.postDelayed({
                val inst = instance
                val prompt = targetGeminiPrompt
                if (inst != null && shouldPasteGeminiPrompt && !prompt.isNullOrBlank()) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            val inputNodes = root.findAccessibilityNodeInfosByViewId("com.google.android.apps.bard:id/chat_input_text")
                                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.google.android.apps.bard:id/input_box") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("Gemini से कहें") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("Ask Gemini") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("Type, talk") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("Type a prompt") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("जेमिनी से पूछें") }
                                .ifEmpty { root.findAccessibilityNodeInfosByText("से कहें") }

                            var textInputNode: AccessibilityNodeInfo? = inputNodes.firstOrNull()
                            if (textInputNode == null) {
                                textInputNode = findFirstEditableNode(root)
                            }

                            if (textInputNode != null) {
                                inst.performSafeClick(textInputNode)
                                val args = Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
                                }
                                textInputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                textInputNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)

                                mainHandler.postDelayed({
                                    val activeRoot = inst.rootInActiveWindow ?: return@postDelayed
                                    val sendButtons = activeRoot.findAccessibilityNodeInfosByViewId("com.google.android.apps.bard:id/send_button")
                                        .ifEmpty { activeRoot.findAccessibilityNodeInfosByViewId("com.google.android.apps.bard:id/submit_button") }
                                        .ifEmpty { activeRoot.findAccessibilityNodeInfosByText("Send") }
                                        .ifEmpty { activeRoot.findAccessibilityNodeInfosByText("भेजें") }

                                    for (btn in sendButtons) {
                                        if (inst.performSafeClick(btn)) {
                                            Log.d(TAG, "Gemini Send button clicked!")
                                            shouldPasteGeminiPrompt = false
                                            return@postDelayed
                                        }
                                    }
                                    if (inst.searchAndClickSendButton(activeRoot)) {
                                        shouldPasteGeminiPrompt = false
                                    } else {
                                        val sendX = inst.resources.displayMetrics.widthPixels * 0.90f
                                        val sendY = inst.resources.displayMetrics.heightPixels * 0.92f
                                        dispatchGestureClick(sendX, sendY)
                                        shouldPasteGeminiPrompt = false
                                    }
                                }, 350)
                                return@postDelayed
                            } else {
                                val inputX = inst.resources.displayMetrics.widthPixels * 0.5f
                                val inputY = inst.resources.displayMetrics.heightPixels * 0.91f
                                dispatchGestureClick(inputX, inputY)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleGeminiPromptRetry", e)
                    }
                    scheduleGeminiPromptRetry(attempt + 1)
                }
            }, 300)
        }

        fun scheduleYouTubeAutoPlayRetry(attempt: Int) {
            if (!shouldAutoClickYouTube || attempt > 25) return
            mainHandler.postDelayed({
                val inst = instance
                if (inst != null && shouldAutoClickYouTube) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            val thumbnails = root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/thumbnail")
                                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/video_info_view") }
                                .ifEmpty { root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/compact_renderer") }

                            for (thumb in thumbnails) {
                                if (inst.performSafeClick(thumb)) {
                                    Log.d(TAG, "Clicked first YouTube video thumbnail to play!")
                                    shouldAutoClickYouTube = false
                                    return@postDelayed
                                }
                            }

                            // Fallback coordinate click on first search result video
                            val clickX = inst.resources.displayMetrics.widthPixels * 0.5f
                            val clickY = inst.resources.displayMetrics.density * 260f
                            if (dispatchGestureClick(clickX, clickY)) {
                                Log.d(TAG, "Dispatched physical click on top YouTube video result")
                                shouldAutoClickYouTube = false
                                return@postDelayed
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleYouTubeAutoPlayRetry", e)
                    }
                    scheduleYouTubeAutoPlayRetry(attempt + 1)
                }
            }, 400)
        }

        private fun findInstagramComposerBox(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val composerIds = listOf(
                "com.instagram.android:id/row_thread_composer_edittext",
                "com.instagram.android:id/composer_edittext",
                "com.instagram.android:id/message_composer_edittext"
            )
            for (id in composerIds) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                if (nodes.isNotEmpty()) return nodes[0]
            }
            val editables = mutableListOf<AccessibilityNodeInfo>()
            collectEditableNodes(root, editables)
            return editables.firstOrNull { node ->
                val b = Rect()
                node.getBoundsInScreen(b)
                val res = node.viewIdResourceName?.lowercase() ?: ""
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.lowercase() ?: "" else ""
                val text = node.text?.toString()?.lowercase() ?: ""
                !res.contains("search") &&
                    (b.top > 700 || hint.contains("message") || hint.contains("मैसेज") || text.contains("message"))
            }
        }

        private fun scheduleInstagramSendRetry(attempt: Int) {
            if (!shouldAutoClickInstagram || attempt > 45) return
            mainHandler.postDelayed({
                val inst = instance
                val message = targetInstagramMessage ?: "हाय"
                val targetUser = targetInstagramUser ?: ""
                if (inst != null && shouldAutoClickInstagram) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            // Step 1: Check if we are ALREADY inside a DM chat thread
                            val composerBox = findInstagramComposerBox(root)
                            if (composerBox != null) {
                                val currentText = composerBox.text?.toString() ?: ""
                                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) composerBox.hintText?.toString() ?: "" else ""
                                val needsText = currentText.isBlank() || currentText.equals(hint, ignoreCase = true) ||
                                    currentText.equals("Message...", ignoreCase = true) || currentText.equals("मैसेज...", ignoreCase = true)

                                if (needsText) {
                                    inst.performSafeClick(composerBox)
                                    composerBox.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                                    val args = Bundle().apply {
                                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
                                    }
                                    val setOk = composerBox.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                    if (!setOk || composerBox.text.isNullOrBlank()) {
                                        try {
                                            val clipboard = inst.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            clipboard?.setPrimaryClip(ClipData.newPlainText("InstagramMsg", message))
                                            composerBox.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                        } catch (_: Exception) {}
                                    }
                                    mainHandler.postDelayed({
                                        val refreshedRoot = inst.rootInActiveWindow ?: return@postDelayed
                                        if (inst.searchAndClickInstagramSend(refreshedRoot)) {
                                            mainHandler.postDelayed({
                                                val verifyRoot = inst.rootInActiveWindow
                                                val verifyBox = verifyRoot?.let { findInstagramComposerBox(it) }
                                                if (verifyBox != null && verifyBox.text.isNullOrBlank()) {
                                                    Log.d(TAG, "Instagram DM verified sent!")
                                                    shouldAutoClickInstagram = false
                                                } else {
                                                    scheduleInstagramSendRetry(attempt + 1)
                                                }
                                            }, 400)
                                        } else {
                                            scheduleInstagramSendRetry(attempt + 1)
                                        }
                                    }, 220)
                                    return@postDelayed
                                } else {
                                    if (inst.searchAndClickInstagramSend(root)) {
                                        shouldAutoClickInstagram = false
                                        return@postDelayed
                                    }
                                }
                            }

                            // Step 2: Check if a Profile screen has a "Message" button
                            val msgButtons = root.findAccessibilityNodeInfosByText("Message")
                                .ifEmpty { root.findAccessibilityNodeInfosByText("मैसेज") }
                            val profileMsgBtn = msgButtons.firstOrNull { node ->
                                val isEditText = node.className?.toString()?.contains("EditText") == true
                                val txt = node.text?.toString()?.trim()?.lowercase() ?: ""
                                !isEditText && (txt == "message" || txt == "मैसेज" || txt == "संदेश")
                            }
                            if (profileMsgBtn != null && inst.performSafeClick(profileMsgBtn)) {
                                Log.d(TAG, "Clicked Instagram profile Message button")
                                scheduleInstagramSendRetry(attempt + 1)
                                return@postDelayed
                            }

                            // Step 3: In Direct Inbox, find user directly OR search for user
                            if (targetUser.isNotBlank() && !targetUser.equals("direct", ignoreCase = true)) {
                                val userVariants = buildContactVariants(targetUser)

                                // 3A. Check visible chat threads first (excluding EditTexts)
                                for (variant in userVariants) {
                                    val directMatches = root.findAccessibilityNodeInfosByText(variant)
                                    val chatNode = directMatches.firstOrNull { node ->
                                        val isEditText = node.className?.toString()?.contains("EditText") == true
                                        val b = Rect()
                                        node.getBoundsInScreen(b)
                                        !isEditText && b.top > 240
                                    }
                                    if (chatNode != null && inst.performSafeClick(chatNode)) {
                                        Log.d(TAG, "Opened Instagram chat row for '$variant'")
                                        scheduleInstagramSendRetry(attempt + 1)
                                        return@postDelayed
                                    }
                                }

                                // 3B. Look for Instagram Search box in Inbox / Direct
                                val searchBoxIds = listOf(
                                    "com.instagram.android:id/search_edit_text",
                                    "com.instagram.android:id/action_bar_search_edit_text",
                                    "com.instagram.android:id/row_search_edit_text"
                                )
                                var searchBox: AccessibilityNodeInfo? = null
                                for (id in searchBoxIds) {
                                    val found = root.findAccessibilityNodeInfosByViewId(id)
                                    if (found.isNotEmpty()) {
                                        searchBox = found[0]
                                        break
                                    }
                                }
                                if (searchBox == null) {
                                    val editables = mutableListOf<AccessibilityNodeInfo>()
                                    collectEditableNodes(root, editables)
                                    searchBox = editables.firstOrNull { node ->
                                        val b = Rect()
                                        node.getBoundsInScreen(b)
                                        b.top in 100..600
                                    }
                                }

                                if (searchBox != null) {
                                    val currentSearch = searchBox.text?.toString() ?: ""
                                    if (!instagramSearchTyped || !currentSearch.contains(targetUser, ignoreCase = true)) {
                                        inst.performSafeClick(searchBox)
                                        val args = Bundle().apply {
                                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetUser)
                                        }
                                        searchBox.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                        instagramSearchTyped = true
                                        mainHandler.postDelayed({ scheduleInstagramSendRetry(attempt + 1) }, 750)
                                        return@postDelayed
                                    }
                                } else {
                                    // 3C. Tap search bar / search placeholder or top-right Direct Inbox button
                                    val inboxButtons = root.findAccessibilityNodeInfosByViewId("com.instagram.android:id/action_bar_inbox_button")
                                        .ifEmpty { root.findAccessibilityNodeInfosByText("Search") }
                                        .ifEmpty { root.findAccessibilityNodeInfosByText("खोजें") }
                                        .ifEmpty { root.findAccessibilityNodeInfosByText("Messages") }
                                    if (inboxButtons.isNotEmpty()) {
                                        inst.performSafeClick(inboxButtons[0])
                                    } else if (attempt == 1) {
                                        // Tap top-right DM icon on Home screen if still on feed
                                        val dm = inst.resources.displayMetrics
                                        dispatchGestureClick(dm.widthPixels * 0.90f, dm.heightPixels * 0.08f)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleInstagramSendRetry", e)
                    }
                    scheduleInstagramSendRetry(attempt + 1)
                }
            }, 400)
        }

        private fun schedulePlayStoreInstallRetry(attempt: Int) {
            if (!shouldAutoClickPlayStoreInstall || attempt > 30) return
            mainHandler.postDelayed({
                val inst = instance
                if (inst != null && shouldAutoClickPlayStoreInstall) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            val labels = listOf("Install", "इंस्टॉल करें", "इंस्टॉल", "Update", "अपडेट करें")
                            for (label in labels) {
                                val nodes = root.findAccessibilityNodeInfosByText(label)
                                val target = nodes.firstOrNull { node ->
                                    val txt = node.text?.toString()?.trim() ?: ""
                                    txt.equals(label, ignoreCase = true)
                                }
                                if (target != null && inst.performSafeClick(target)) {
                                    Log.d(TAG, "Clicked Play Store '$label' button!")
                                    shouldAutoClickPlayStoreInstall = false
                                    return@postDelayed
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in schedulePlayStoreInstallRetry", e)
                    }
                    schedulePlayStoreInstallRetry(attempt + 1)
                }
            }, 450)
        }

        private fun scheduleAiStudioPromptRetry(attempt: Int) {
            if (!shouldPasteAiStudioPrompt || attempt > 30) return
            mainHandler.postDelayed({
                val inst = instance
                val prompt = targetAiStudioPrompt
                if (inst != null && shouldPasteAiStudioPrompt && !prompt.isNullOrBlank()) {
                    try {
                        val root = inst.rootInActiveWindow
                        if (root != null) {
                            val editables = mutableListOf<AccessibilityNodeInfo>()
                            collectEditableNodes(root, editables)
                            val promptBox = editables.firstOrNull { node ->
                                val res = node.viewIdResourceName?.lowercase() ?: ""
                                !res.contains("url_bar") && !res.contains("omnibox")
                            }
                            if (promptBox != null) {
                                inst.performSafeClick(promptBox)
                                val args = Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
                                }
                                promptBox.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                                promptBox.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                mainHandler.postDelayed({
                                    val activeRoot = inst.rootInActiveWindow ?: return@postDelayed
                                    val buildBtns = activeRoot.findAccessibilityNodeInfosByText("Build")
                                        .ifEmpty { activeRoot.findAccessibilityNodeInfosByText("Run") }
                                        .ifEmpty { activeRoot.findAccessibilityNodeInfosByText("Send") }
                                    for (btn in buildBtns) {
                                        if (inst.performSafeClick(btn)) {
                                            shouldPasteAiStudioPrompt = false
                                            return@postDelayed
                                        }
                                    }
                                    shouldPasteAiStudioPrompt = false
                                }, 350)
                                return@postDelayed
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in scheduleAiStudioPromptRetry", e)
                    }
                    scheduleAiStudioPromptRetry(attempt + 1)
                }
            }, 450)
        }

        private fun findFirstEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isEditable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findFirstEditableNode(child)
                if (found != null) return found
            }
            return null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            // Programmatically set serviceInfo to guarantee compatibility with ColorOS, OxygenOS, and stock Android
            val info = AccessibilityServiceInfo().apply {
                eventTypes = AccessibilityEvent.TYPES_ALL_MASK
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                notificationTimeout = 50
            }
            serviceInfo = info
            Log.i(TAG, "Maya Automation Accessibility Service Connected and Configured successfully!")
        } catch (e: Exception) {
            Log.e(TAG, "Error in onServiceConnected", e)
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            val packageName = event.packageName?.toString() ?: ""

            // Note: WhatsApp typing & send is coordinated by scheduleWhatsAppSearchRetry / scheduleWhatsAppSendRetry
            // so we NEVER accidentally click the empty Voice Note mic icon prematurely!
            if (shouldSearchAndSendWhatsApp && packageName.contains("whatsapp")) {
                scheduleWhatsAppSearchRetry(0)
            }

            // Gemini prompt flow
            if (shouldPasteGeminiPrompt && (packageName.contains("bard") || packageName.contains("gemini"))) {
                scheduleGeminiPromptRetry(0)
            }

            // Play Store install click
            if (shouldAutoClickPlayStoreInstall && packageName.contains("vending")) {
                schedulePlayStoreInstallRetry(0)
            }

            // AI Studio prompt paste in browser
            if (shouldPasteAiStudioPrompt && (packageName.contains("chrome") || packageName.contains("browser"))) {
                scheduleAiStudioPromptRetry(0)
            }

            // Smart Full-Screen Ad Auto-Skipper (skips Canva/AppLovin/Unity/AdMob ads without tapping Install/GET!)
            if (!shouldAutoClickPlayStoreInstall &&
                !shouldSearchAndSendWhatsApp &&
                !shouldAutoClickInstagram &&
                !com.example.automation.GamePlayerAgent.isRunning()
            ) {
                com.example.automation.AdSkipperManager.onAccessibilityScreenEvent(
                    service = this,
                    packageName = packageName,
                    className = event.className?.toString() ?: ""
                )
            }
        } catch (e: Throwable) {
            // Never let any exception bubble up to Android OS to prevent "malfunctioning" state!
            Log.e(TAG, "Handled exception in onAccessibilityEvent", e)
        }
    }

    // --- WhatsApp Automation ---

    private fun isVoiceRecordButton(node: AccessibilityNodeInfo): Boolean {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val txt = node.text?.toString()?.lowercase() ?: ""
        return desc.contains("voice") || desc.contains("audio") || desc.contains("record") ||
                desc.contains("mic") || desc.contains("वॉयस") || desc.contains("माइक") ||
                desc.contains("रिकॉर्ड") || txt.contains("voice")
    }

    fun searchAndClickSendButton(node: AccessibilityNodeInfo, allowVoiceButtonFallback: Boolean = false): Boolean {
        try {
            val strictSendIds = listOf(
                "com.whatsapp:id/send",
                "com.whatsapp:id/entry_send_button",
                "com.whatsapp:id/send_button",
                "com.whatsapp.w4b:id/send",
                "com.whatsapp.w4b:id/entry_send_button",
                "com.whatsapp:id/send_button_container",
                "com.whatsapp:id/btn_send",
                "com.whatsapp:id/send_fab"
            )
            for (id in strictSendIds) {
                val sendButtons = node.findAccessibilityNodeInfosByViewId(id)
                for (button in sendButtons) {
                    if (!isVoiceRecordButton(button) && performSafeClick(button)) {
                        return true
                    }
                }
            }
            if (allowVoiceButtonFallback) {
                val sharedIds = listOf("com.whatsapp:id/voice_note_or_send_button")
                for (id in sharedIds) {
                    val btns = node.findAccessibilityNodeInfosByViewId(id)
                    for (btn in btns) {
                        if (!isVoiceRecordButton(btn) && performSafeClick(btn)) return true
                    }
                }
            }
            return recursiveSearchAndClickSend(node)
        } catch (e: Exception) {
            Log.e(TAG, "Error in searchAndClickSendButton", e)
            return false
        }
    }

    private fun recursiveSearchAndClickSend(node: AccessibilityNodeInfo): Boolean {
        try {
            if (!isVoiceRecordButton(node)) {
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                val text = node.text?.toString()?.lowercase() ?: ""

                if (desc == "send" || desc == "send message" || desc == "भेजें" ||
                    desc.contains("bheje") || desc.contains("sandesh") || desc == "envio" || text == "send" || text == "भेजें"
                ) {
                    if (performSafeClick(node)) return true
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    if (recursiveSearchAndClickSend(child)) return true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in recursiveSearchAndClickSend", e)
        }
        return false
    }

    // --- Instagram Automation ---

    fun searchAndClickInstagramSend(root: AccessibilityNodeInfo): Boolean {
        try {
            val sendIds = listOf(
                "com.instagram.android:id/row_thread_composer_button_send",
                "com.instagram.android:id/row_thread_composer_send_button",
                "com.instagram.android:id/action_bar_button_action",
                "com.instagram.android:id/button_send"
            )
            for (id in sendIds) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                for (node in nodes) {
                    if (performSafeClick(node)) return true
                }
            }

            val descNodes = root.findAccessibilityNodeInfosByText("Send")
                .ifEmpty { root.findAccessibilityNodeInfosByText("भेजें") }
            for (node in descNodes) {
                val isEditText = node.className?.toString()?.contains("EditText") == true
                if (!isEditText && performSafeClick(node)) return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in searchAndClickInstagramSend", e)
        }
        return false
    }

    fun performSafeClick(node: AccessibilityNodeInfo): Boolean {
        try {
            var clicked = false
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                clicked = true
            }

            if (!clicked) {
                var parent = node.parent
                while (parent != null) {
                    if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        clicked = true
                        break
                    }
                    parent = parent.parent
                }
            }

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.isEmpty && bounds.centerX() > 0 && bounds.centerY() > 0) {
                val x = bounds.centerX().toFloat()
                val y = bounds.centerY().toFloat()
                if (dispatchGestureClick(x, y)) {
                    clicked = true
                }
            }
            return clicked
        } catch (e: Exception) {
            Log.e(TAG, "Error in performSafeClick", e)
            return false
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Maya Automation Accessibility Service Interrupted")
    }
}
