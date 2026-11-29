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
import androidx.core.content.FileProvider
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val APP_URL = "https://zodi-ai-core.vercel.app/"
private const val APP_HOST = "zodi-ai-core.vercel.app"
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
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(getString(R.string.default_web_client_id))
                .setAutoSelectEnabled(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val response = credentialManager.getCredential(this@MainActivity, request)
            val credential = response.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                sendGoogleSignInResult(requestId, null, "Le compte Google sélectionné n'est pas compatible.")
                return
            }

            val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
            val idToken = googleCredential.idToken
            firebaseAuth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                .addOnCompleteListener(this@MainActivity) { task ->
                    if (task.isSuccessful) {
                        sendGoogleSignInResult(requestId, idToken, null)
                    } else {
                        sendGoogleSignInResult(
                            requestId,
                            null,
                            "Firebase n'a pas pu valider le compte Google. Vérifie la configuration Firebase."
                        )
                    }
                }
        } catch (error: GetCredentialException) {
            val message = if (error.type.contains("NO_CREDENTIAL", ignoreCase = true)) {
                "Aucun compte Google disponible sur cet appareil. Ajoute un compte Google puis réessaie."
            } else {
                "Connexion Google annulée ou indisponible. Réessaie."
            }
            sendGoogleSignInResult(requestId, null, message)
        } catch (error: Exception) {
            sendGoogleSignInResult(requestId, null, "La connexion Google a échoué. Réessaie.")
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
                    .setMessage("La version 1.7.5.4 est téléchargée et vérifiée. Veux-tu l'installer maintenant ?")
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
}
