package com.wstxda.switchai.assistant

import android.content.Intent
import android.net.Uri
import com.wstxda.switchai.R
import com.wstxda.switchai.activity.AssistantActivity
import com.wstxda.switchai.logic.PreferenceHelper
import com.wstxda.switchai.logic.openAssistant
import com.wstxda.switchai.utils.AssistantProperties
import com.wstxda.switchai.utils.Constants

/** Open ChatGPT Voice through its exported URL, not a protected activity. */
class ChatGPTAssistant : AssistantActivity() {
    companion object : AssistantProperties {
        override val packageName = "com.openai.chatgpt"
    }

    override fun onCreateInternal() {
        val useVoice = PreferenceHelper(this)
            .getBoolean(Constants.VOICE_INPUT_PREF_KEY, true)
        val launchIntent = if (useVoice) {
            Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/voice")).apply {
                setPackage(Companion.packageName)
            }
        } else {
            createAssistantIntent(
                packageName = Companion.packageName,
                defaultActivity = "com.openai.chatgpt.MainActivity",
                voiceInputActivity = "com.openai.chatgpt.MainActivity"
            )
        }
        openAssistant(
            intents = listOf(launchIntent),
            errorMessage = R.string.assistant_application_not_found
        )
    }
}
