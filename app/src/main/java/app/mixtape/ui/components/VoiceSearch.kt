package app.mixtape.ui.components

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Voice search that understands English and Arabic without switching languages: you just speak.
 *
 * The phone's speech recogniser listens with language detection on and both languages allowed,
 * and can switch language mid-sentence (Android 14+). On older phones, or if the recogniser
 * can't do that, Google's voice pop-up opens with Arabic added as a second language.
 */
object VoiceLanguages {
    /** Your phone's language (usually English) plus Arabic. */
    fun list(): ArrayList<String> {
        val main = Locale.getDefault().toLanguageTag().ifBlank { "en-AU" }
        val mainIsArabic = main.startsWith("ar")
        return arrayListOf(if (mainIsArabic) "en-AU" else main, "ar-EG").let {
            if (mainIsArabic) arrayListOf(main, "en-AU") else it
        }
    }

    fun intent(): Intent {
        val langs = list()
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, langs[0])
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langs[0])
            // Google's recogniser also listens for these (how Gboard does two languages at once).
            .putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", langs.drop(1).toTypedArray())
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .apply {
                if (Build.VERSION.SDK_INT >= 34) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, langs)
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_HIGH_PRECISION)
                    putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, langs)
                }
            }
    }
}

/**
 * The mic button's behaviour: returns a function that starts listening. [onResult] gets what was
 * said, in whichever language it was said.
 */
@Composable
fun rememberVoiceSearch(onResult: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    var listening by remember { mutableStateOf(false) }

    // Fallback: Google's own pop-up, with both languages.
    val popup = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let(onResult)
        }
    }
    fun openPopup() {
        try {
            popup.launch(VoiceLanguages.intent().putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak in English or Arabic"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "Voice search needs the Google app on this phone", Toast.LENGTH_LONG).show()
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) listening = true else openPopup() // the pop-up doesn't need the permission
    }

    if (listening) {
        VoiceDialog(
            onResult = { listening = false; onResult(it) },
            onFallback = { listening = false; openPopup() },
            onDismiss = { listening = false },
        )
    }

    return {
        val inApp = Build.VERSION.SDK_INT >= 34 && SpeechRecognizer.isRecognitionAvailable(context)
        when {
            !inApp -> openPopup()
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> listening = true
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}

/** "Listening…" sheet: shows the words as you say them, and which language it heard. */
@Composable
private fun VoiceDialog(onResult: (String) -> Unit, onFallback: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var heard by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Listening… speak in English or Arabic") }
    var level by remember { mutableFloatStateOf(0f) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }

    DisposableEffect(attempt) {
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        failed = false
        status = "Listening… speak in English or Arabic"
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { status = "Got it…" }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { heard = it }
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (!text.isNullOrEmpty()) onResult(text)
                else { failed = true; status = "Didn't catch that. Try again." }
            }
            override fun onLanguageDetection(results: Bundle) {
                val lang = results.getString(SpeechRecognizer.DETECTED_LANGUAGE).orEmpty()
                status = if (lang.startsWith("ar")) "Listening… (Arabic)" else if (lang.isNotEmpty()) "Listening… (English)" else status
            }
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (heard.isNotBlank()) onResult(heard)
                        else { failed = true; status = "Didn't catch that. Try again." }
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> onFallback()
                    // The recogniser can't do two languages here (or isn't set up): use Google's pop-up.
                    else -> onFallback()
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        recognizer.startListening(VoiceLanguages.intent().putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        onDispose { runCatching { recognizer.cancel(); recognizer.destroy() } }
    }

    val pulse by animateFloatAsState(1f + level * 0.35f, label = "mic")
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            if (failed) TextButton(onClick = { heard = ""; attempt++ }) { Text("Try again") }
            else if (heard.isNotBlank()) TextButton(onClick = { onResult(heard) }) { Text("Search") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Box(
                    Modifier.size(84.dp).scale(pulse).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Mic, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                Spacer(Modifier.height(16.dp))
                Text(
                    heard.ifBlank { " " },
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        },
    )
}
