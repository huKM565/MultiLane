package org.olcbox.app.ui.activities

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.olcbox.app.ui.components.kit.PkScreenHeader
import org.olcbox.app.ui.theme.LocalPkPalette
import org.olcbox.app.vpn.AndroidVkAuthStore
import java.util.concurrent.atomic.AtomicBoolean

private const val VK_LOGIN_URL = "https://m.vk.ru/"

private const val VK_TOKEN_CAPTURE_JS = """
(function() {
  if (!window.__vkTokHooked) {
    window.__vkTokHooked = true;
    var rx = /access_token=(vk[12]\.[A-Za-z0-9._-]+)/;
    function scanBody(body) {
      if (!body) return;
      try {
        if (typeof body === 'string') {
          var m = body.match(rx);
          if (m && m[1] && window.VkAuthBridge) window.VkAuthBridge.onToken(m[1]);
        } else if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) {
          var t = body.get('access_token');
          if (t && /^vk[12]\./.test(t) && window.VkAuthBridge) window.VkAuthBridge.onToken(t);
        } else if (typeof FormData !== 'undefined' && body instanceof FormData) {
          var tf = body.get('access_token');
          if (tf && /^vk[12]\./.test(tf) && window.VkAuthBridge) window.VkAuthBridge.onToken(tf);
        }
      } catch (e) {}
    }
    if (window.fetch) {
      var origFetch = window.fetch;
      window.fetch = function(input, init) {
        if (init && init.body) scanBody(init.body);
        return origFetch.apply(this, arguments);
      };
    }
    if (window.XMLHttpRequest && XMLHttpRequest.prototype.send) {
      var origSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.send = function(body) {
        scanBody(body);
        return origSend.apply(this, arguments);
      };
    }
  }
  function tryWebToken(appId, fallbackId) {
    if (!window.fetch || !window.VkAuthBridge) return;
    fetch('https://login.vk.ru/?act=web_token', {
      method: 'POST',
      credentials: 'include',
      headers: {'Content-Type': 'application/x-www-form-urlencoded'},
      body: 'version=1&app_id=' + appId
    }).then(function(r) { return r.json(); }).then(function(j) {
      if (j && j.type === 'okay' && j.data && j.data.access_token) {
        window.VkAuthBridge.onToken(j.data.access_token);
      } else if (fallbackId) {
        tryWebToken(fallbackId, null);
      }
    }).catch(function() {
      if (fallbackId) tryWebToken(fallbackId, null);
    });
  }
  tryWebToken('7879029', '6287487');
})();
"""

@Composable
internal fun VkAuthSettingsContent(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var authState by remember { mutableStateOf(AndroidVkAuthStore.load(context)) }
    var showWebView by remember { mutableStateOf(false) }
    var manualToken by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = showWebView) {
        showWebView = false
    }

    if (showWebView) {
        Column(modifier = Modifier.fillMaxSize()) {
            PkScreenHeader(title = "Вход в VK", onBack = { showWebView = false })
            VkLoginWebView(
                modifier = Modifier.fillMaxSize(),
                onTokenCaptured = { tok ->
                    showWebView = false
                    busy = true
                    errorText = null
                    scope.launch {
                        val res = AndroidVkAuthStore.exchangeAndSave(context, tok)
                        res.onSuccess {
                            authState = it
                            manualToken = ""
                        }.onFailure {
                            errorText = it.message ?: "Ошибка авторизации VK"
                        }
                        busy = false
                    }
                }
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PkScreenHeader(title = "VK Calls", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (authState.isAuthorized) {
                            "Авторизован: ${authState.label}"
                        } else {
                            "Не авторизован"
                        },
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Токен автоматически подставляется во все профили VK Calls.",
                        color = LocalPkPalette.current.textDim,
                        fontSize = 12.sp
                    )
                }
            }

            if (busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (errorText != null) {
                Text(
                    text = errorText.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 13.sp
                )
            }

            Button(
                onClick = {
                    errorText = null
                    showWebView = true
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Войти через VK")
            }

            if (authState.isAuthorized) {
                TextButton(
                    onClick = {
                        AndroidVkAuthStore.clear(context)
                        authState = AndroidVkAuthStore.load(context)
                        errorText = null
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Выйти")
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            OutlinedTextField(
                value = manualToken,
                onValueChange = { manualToken = it },
                label = { Text("Токен VK вручную") },
                placeholder = { Text("vk1.a.… / \$… / group:id:vk1.a.…") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = {
                    busy = true
                    errorText = null
                    scope.launch {
                        val res = AndroidVkAuthStore.exchangeAndSave(context, manualToken)
                        res.onSuccess {
                            authState = it
                            manualToken = ""
                        }.onFailure {
                            errorText = it.message ?: "Не удалось сохранить токен"
                        }
                        busy = false
                    }
                },
                enabled = !busy && manualToken.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Сохранить токен")
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VkLoginWebView(
    modifier: Modifier = Modifier,
    onTokenCaptured: (String) -> Unit
) {
    val delivered = remember { AtomicBoolean(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { view ->
                view.stopLoading()
                view.removeJavascriptInterface("VkAuthBridge")
                view.destroy()
            }
            webViewRef = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(this, true)

                val bridge = object {
                    @JavascriptInterface
                    fun onToken(token: String) {
                        val trimmed = token.trim()
                        if (trimmed.isNotEmpty() && delivered.compareAndSet(false, true)) {
                            post { onTokenCaptured(trimmed) }
                        }
                    }
                }
                addJavascriptInterface(bridge, "VkAuthBridge")
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val scheme = request?.url?.scheme?.lowercase().orEmpty()
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(VK_TOKEN_CAPTURE_JS, null)
                    }
                }
                loadUrl(VK_LOGIN_URL)
                webViewRef = this
            }
        }
    )
}

@Composable
internal fun VkAuthPromptDialog(
    onDismiss: () -> Unit,
    onAuthorized: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var manualMode by remember { mutableStateOf(false) }
    var manualToken by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                PkScreenHeader(title = "Вход в VK", onBack = onDismiss)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (manualMode) "Вставьте токен VK" else "Войдите в VK для подключения",
                        color = LocalPkPalette.current.textDim,
                        fontSize = 12.sp
                    )
                    TextButton(
                        onClick = {
                            manualMode = !manualMode
                            errorText = null
                        },
                        enabled = !busy
                    ) {
                        Text(if (manualMode) "Войти через браузер" else "Токен вручную")
                    }
                }
                errorText?.let { err ->
                    Text(
                        text = err,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    )
                }
                if (busy) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = "Подключаем аккаунт VK…",
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 14.sp
                            )
                        }
                    }
                } else if (manualMode) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedTextField(
                            value = manualToken,
                            onValueChange = { manualToken = it },
                            label = { Text("Токен vk1.a… / cuid:… / $…") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                busy = true
                                errorText = null
                                scope.launch {
                                    val res = AndroidVkAuthStore.exchangeAndSave(context, manualToken)
                                    res.onSuccess {
                                        busy = false
                                        onAuthorized()
                                    }.onFailure {
                                        busy = false
                                        errorText = it.message ?: "Не удалось сохранить токен"
                                    }
                                }
                            },
                            enabled = manualToken.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Сохранить и подключиться")
                        }
                    }
                } else {
                    VkLoginWebView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        onTokenCaptured = { tok ->
                            busy = true
                            errorText = null
                            scope.launch {
                                val res = AndroidVkAuthStore.exchangeAndSave(context, tok)
                                res.onSuccess {
                                    busy = false
                                    onAuthorized()
                                }.onFailure {
                                    busy = false
                                    errorText = it.message ?: "Ошибка авторизации VK"
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}
