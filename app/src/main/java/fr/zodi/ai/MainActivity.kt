package fr.zodi.ai

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import java.io.File
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private val APP_URL = BuildConfig.ZODIX_APP_URL
private val APP_HOST = Uri.parse(APP_URL).host.orEmpty()
private const val CONVERSATIONS_KEY = "zodi-conversations-v2"

class MainActivity : ComponentActivity() {
    private lateinit var webView: WebView
    private lateinit var credentialManager: CredentialManager
    private lateinit var firebaseAuth: FirebaseAuth
    private lateinit var filePicker: ActivityResultLauncher<Intent>
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraFile: File? = null
    private var pendingCameraUri: Uri? = null
    private var updateCheckInProgress = false
    private val chatPreferences by lazy { getSharedPreferences("zodi_chat", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialManager = CredentialManager.create(this)
        firebaseAuth = FirebaseAuth.getInstance()
        window.statusBarColor = Color.rgb(18, 18, 22)
        window.navigationBarColor = Color.rgb(18, 18, 22)
        window.decorView.systemUiVisibility = 0
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback
            fileChooserCallback = null
            val cameraUri = pendingCameraUri
            val cameraFile = pendingCameraFile
            pendingCameraUri = null
            pendingCameraFile = null
            val selected = if (result.resultCode == RESULT_OK && cameraUri != null && cameraFile?.exists() == true && cameraFile.length() > 0L) {
                arrayOf(cameraUri)
            } else if (result.resultCode == RESULT_OK) {
                extractSelectedUris(result.data)
            } else {
                cameraFile?.delete()
                null
            }
            callback?.onReceiveValue(selected)
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.rgb(33, 33, 33))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Respect the device-width viewport and let the shared responsive UI control layout.
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.textZoom = 100
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
            settings.userAgentString = settings.userAgentString + " ZodiAI-Android"
            addJavascriptInterface(NativeBridge(), "ZodiNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    routeUrl(request.url)
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    routeUrl(Uri.parse(url))
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    if (newProgress == 100) installWebCompatibilityAndMigrateHistory()
                }
                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = callback
                    return try {
                        val acceptsImages = params.acceptTypes.any {
                            it.trim().lowercase().let { type -> type.startsWith("image/") || type == "image" }
                        }
                        val captureIntent = if (params.isCaptureEnabled && acceptsImages) {
                            createCameraCaptureIntent() ?: createImagePickerIntent(params)
                        } else if (acceptsImages) {
                            createImagePickerIntent(params)
                        } else {
                            params.createIntent()
                        }
                        val chooserIntent = if (captureIntent.action == MediaStore.ACTION_IMAGE_CAPTURE) {
                            captureIntent
                        } else {
                            Intent.createChooser(captureIntent, if (acceptsImages) "Choisir une photo" else "Choisir un fichier")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        filePicker.launch(chooserIntent)
                        true
                    } catch (_: Exception) {
                        fileChooserCallback = null
                        callback.onReceiveValue(null)
                        false
                    }
                }
            }
        }

        setContentView(webView)
        webView.loadUrl(APP_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack()
                else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        lifecycleScope.launch {
            delay(1800)
            checkAndPromptForUpdates()
        }
    }

    /**
     * Native Google sign-in for the WebView account screen.
     * The Google ID token is also returned to the Web app, which creates its
     * own Firebase JS session for the same ZODIX account.
     */
    private suspend fun performNativeGoogleSignIn(requestId: String) {
        try {
            val serverClientId = getString(R.string.default_web_client_id)
            // First try the account already authorized on this device (no UI),
            // then show the Google account picker when nothing is remembered yet.
            val credential = requestGoogleIdCredential(serverClientId, filterByAuthorizedAccounts = true, autoSelect = true)
                ?: requestGoogleIdCredential(serverClientId, filterByAuthorizedAccounts = false, autoSelect = false)
            if (credential == null) {
                sendGoogleSignInResult(requestId, null, "Le compte Google sélectionné n'est pas compatible avec ZODIX. Réessaie avec un autre compte.")
                return
            }

            val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
            val idToken = googleCredential.idToken
            if (idToken.isBlank()) {
                sendGoogleSignInResult(requestId, null, "Google n'a pas renvoyé de jeton d'identité. Réessaie.")
                return
            }
            firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                .addOnCompleteListener(this@MainActivity) { task ->
                    if (task.isSuccessful) {
                        sendGoogleSignInResult(requestId, idToken, null)
                    } else {
                        Log.w(TAG, "Firebase rejected the Google ID token", task.exception)
                        sendGoogleSignInResult(
                            requestId,
                            null,
                            "Firebase a refusé le compte Google. Vérifie que l'empreinte SHA-1 de cette APK est enregistrée dans Firebase pour fr.zodi.ai, puis réessaie."
                        )
                    }
                }
        } catch (error: GetCredentialCancellationException) {
            Log.w(TAG, "Google sign-in canceled", error)
            sendGoogleSignInResult(requestId, null, "Connexion Google annulée.")
        } catch (error: NoCredentialException) {
            Log.w(TAG, "No Google account available", error)
            sendGoogleSignInResult(requestId, null, "Aucun compte Google n'est disponible sur cet appareil. Ajoute un compte Google dans les réglages Android puis réessaie.")
        } catch (error: GetCredentialProviderConfigurationException) {
            Log.w(TAG, "Credential provider missing or outdated", error)
            sendGoogleSignInResult(requestId, null, "Google Play Services est absent ou trop ancien sur cet appareil. Mets-le à jour puis réessaie.")
        } catch (error: GetCredentialUnsupportedException) {
            Log.w(TAG, "Credential Manager unsupported", error)
            sendGoogleSignInResult(requestId, null, "La connexion Google n'est pas disponible sur cet appareil.")
        } catch (error: GetCredentialException) {
            Log.w(TAG, "Google sign-in failed (${error.type})", error)
            sendGoogleSignInResult(requestId, null, "La connexion Google a échoué. Si tu n'as pas annulé, vérifie le compte Google de l'appareil puis réessaie.")
        } catch (error: Exception) {
            Log.w(TAG, "Google sign-in failed", error)
            sendGoogleSignInResult(requestId, null, "La connexion Google a échoué. Réessaie.")
        }
    }

    /** Returns the Google credential, or null when no authorized account is remembered yet. */
    private suspend fun requestGoogleIdCredential(
        serverClientId: String,
        filterByAuthorizedAccounts: Boolean,
        autoSelect: Boolean
    ): CustomCredential? {
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(filterByAuthorizedAccounts)
            .setServerClientId(serverClientId)
            .setAutoSelectEnabled(autoSelect)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()
        return try {
            val credential = credentialManager.getCredential(this@MainActivity, request).credential
            if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) credential else null
        } catch (error: NoCredentialException) {
            // No previously authorized account: the caller falls back to the account picker.
            if (filterByAuthorizedAccounts) null else throw error
        }
    }

    private fun sendGoogleSignInResult(requestId: String, idToken: String?, error: String?) {
        val requestLiteral = JSONObject.quote(requestId)
        val tokenLiteral = idToken?.let { JSONObject.quote(it) } ?: "null"
        val errorLiteral = error?.let { JSONObject.quote(it) } ?: "null"
        val script = "window.__zodixGoogleSignInResult?.($requestLiteral, $tokenLiteral, $errorLiteral);"
        if (::webView.isInitialized) webView.post { webView.evaluateJavascript(script, null) }
    }

    private fun signOutNativeGoogle() {
        firebaseAuth.signOut()
        lifecycleScope.launch {
            runCatching {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            }
        }
    }

    private suspend fun checkAndPromptForUpdates(manual: Boolean = false) {
        if (updateCheckInProgress || isFinishing) return
        updateCheckInProgress = true
        try {
            val update = AppUpdater.downloadIfAvailable(this@MainActivity)
            if (update != null && !isFinishing) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Mise à jour ZODIX disponible")
                    .setMessage("La nouvelle version de ZODIX est téléchargée et vérifiée. Veux-tu l'installer maintenant ?")
                    .setPositiveButton("Installer") { _, _ ->
                        runCatching { AppUpdater.install(this@MainActivity, update) }
                            .onFailure {
                                Toast.makeText(this@MainActivity, "Installation impossible : ${it.message}", Toast.LENGTH_LONG).show()
                            }
                    }
                    .setNegativeButton("Plus tard", null)
                    .setCancelable(true)
                    .show()
            } else if (update == null && manual && !isFinishing) {
                Toast.makeText(this@MainActivity, "ZODIX est déjà à jour.", Toast.LENGTH_SHORT).show()
            }
        } catch (error: Exception) {
            if (!isFinishing) {
                Toast.makeText(
                    this@MainActivity,
                    "Vérification des mises à jour impossible : ${error.message ?: "erreur réseau"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        } finally {
            updateCheckInProgress = false
        }
    }

    /**
     * Use Android's image document picker explicitly instead of WebView's generic
     * createIntent(), which can return a provider-specific intent with no usable URI
     * on some Android photo-picker implementations.
     */
    private fun createImagePickerIntent(params: WebChromeClient.FileChooserParams): Intent {
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
    }

    /** Collect both the single-result URI and ClipData results returned by gallery apps. */
    private fun extractSelectedUris(data: Intent?): Array<Uri>? {
        if (data == null) return null
        val uris = linkedSetOf<Uri>()
        data.data?.let { uris.add(it) }
        data.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index).uri?.let { uris.add(it) }
            }
        }
        return uris.takeIf { it.isNotEmpty() }?.toTypedArray()
    }

    private fun createCameraCaptureIntent(): Intent? {
        val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (camera.resolveActivity(packageManager) == null) return null
        return runCatching {
            val cameraDirectory = File(cacheDir, "camera").apply { mkdirs() }
            val photo = File.createTempFile("zodi-camera-", ".jpg", cameraDirectory)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photo)
            pendingCameraFile = photo
            pendingCameraUri = uri
            camera.putExtra(MediaStore.EXTRA_OUTPUT, uri)
            camera.clipData = ClipData.newUri(contentResolver, "ZODIX photo", uri)
            camera.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            camera
        }.getOrNull()
    }

    private fun routeUrl(uri: Uri): Boolean {
        if (uri.scheme == "https" && uri.host == APP_HOST) return false
        if (uri.scheme == "http" || uri.scheme == "https" || uri.scheme == "mailto" || uri.scheme == "tel") {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        }
        return true
    }

    private inner class NativeBridge {
        @JavascriptInterface
        fun signInWithGoogle(requestId: String) {
            runOnUiThread {
                lifecycleScope.launch { performNativeGoogleSignIn(requestId) }
            }
        }

        @JavascriptInterface
        fun signOutGoogle() {
            runOnUiThread { signOutNativeGoogle() }
        }

        @JavascriptInterface
        fun checkForUpdates() {
            runOnUiThread {
                lifecycleScope.launch { checkAndPromptForUpdates(manual = true) }
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread {
                runCatching {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    startActivity(Intent.createChooser(intent, "Partager avec"))
                }.onFailure {
                    Toast.makeText(this@MainActivity, "Partage indisponible", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Zodi AI", text))
                Toast.makeText(this@MainActivity, "Copié", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("JavascriptInterface")
    private fun installWebCompatibilityAndMigrateHistory() {
        val saved = chatPreferences.getString("conversations", null)
            ?: chatPreferences.getString("messages", null)
        val migration = if (saved.isNullOrBlank()) "" else {
            val rawLiteral = JSONObject.quote(saved)
            """
            (() => {
              const key = "$CONVERSATIONS_KEY";
              try {
                let old = JSON.parse($rawLiteral);
                if (Array.isArray(old) && old.length && !old[0].messages && !old[0].Messages) {
                  old = [{ id: "android-legacy", title: "Conversation importée", updatedAt: Date.now(), messages: old }];
                }
                const normalized = (Array.isArray(old) ? old : []).map((c, i) => ({
                  id: c.id || c.Id || ("android-" + i),
                  title: c.title || c.Title || "Conversation importée",
                  updatedAt: c.updatedAt || c.UpdatedAt || Date.now(),
                  messages: (c.messages || c.Messages || []).map(m => ({
                    role: m.role || m.Role || "assistant",
                    content: m.content || m.Content || "",
                    images: (m.images || m.Images || []).map(img => ({
                      dataUrl: img.dataUrl || img.DataUrl || "",
                      mimeType: img.mimeType || img.MimeType || "image/jpeg",
                      name: img.name || img.Name || "Photo"
                    }))
                  }))
                }));
                const existing = JSON.parse(localStorage.getItem(key) || "[]");
                const known = new Set(existing.map(item => item.id));
                const merged = [...existing, ...normalized.filter(item => !known.has(item.id))];
                if (merged.length > existing.length) {
                  localStorage.setItem(key, JSON.stringify(merged));
                  location.reload();
                }
              } catch (_) {}
            })();
            """.trimIndent()
        }
        val bridge = """
            (() => {
              if (window.__zodiNativeBridgeInstalled) return;
              window.__zodiNativeBridgeInstalled = true;
              const native = window.ZodiNative;
              if (!native) return;
              if (!navigator.share) {
                Object.defineProperty(navigator, "share", {
                  configurable: true,
                  value: async (data = {}) => native.shareText([data.title, data.text, data.url].filter(Boolean).join("\n"))
                });
              }
              try {
                Object.defineProperty(navigator, "clipboard", {
                  configurable: true,
                  value: { writeText: async (text) => native.copyText(String(text)) }
                });
              } catch (_) {}
            })();
        """.trimIndent()
        webView.evaluateJavascript(bridge, null)
        if (migration.isNotBlank()) webView.evaluateJavascript(migration, null)
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        webView.stopLoading()
        webView.removeJavascriptInterface("ZodiNative")
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "ZodixAuth"
    }
}
