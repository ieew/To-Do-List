package com.todo.android.feature.ai

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.todo.android.core.designsystem.Tokens
import com.todo.android.core.designsystem.TodoTheme

/** 网页版 DeepSeek 在本 App 内的入口地址。 */
internal const val DEEPSEEK_HOME = "https://chat.deepseek.com/"

/**
 * 内嵌 DeepSeek 网页。
 *
 * 登录态：WebView 的 Cookie 默认持久化在应用私有目录（`app_webview`），配合
 * `CookieManager` 与 `domStorageEnabled`，登录后杀进程重开仍在登录态；
 * 不需要额外加密存储，也不经过任何服务器。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DeepSeekWebView(
    modifier: Modifier = Modifier,
    /**
     * 单调递增的刷新令牌：每次变化都让 WebView 重新加载当前页。
     * 用于「重新加载」按钮与外部请求回到对话页。
     */
    reloadToken: Int = 0,
) {
    val colors = TodoTheme.colors

    var webView by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableStateOf(0) }
    var errorText by remember { mutableStateOf<String?>(null) }
    // 页面状态随 Activity 重建（旋转 / 改主题 / 字体缩放）恢复，避免被迫重新登录。
    val savedState = rememberSaveable { mutableStateOf<Bundle?>(null) }
    // WebChromeClient 的文件选择回调：必须挂在 WebView 上等用户选完再回传。
    val pendingFileCallback = remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    // DeepSeek 输入框的「上传图片」走 WebChromeClient，没有这条链路点了没反应。
    val fileChooser = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = pendingFileCallback.value
        pendingFileCallback.value = null
        if (callback == null) return@rememberLauncherForActivityResult
        // parseResult 的平台签名是 Uri[]（通配数组），统一转成 Array<Uri> 再回传。
        val uris: Array<Uri> = if (result.resultCode == android.app.Activity.RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
                ?.map { it as Uri }
                ?.toTypedArray()
                ?: emptyArray()
        } else {
            emptyArray()
        }
        callback.onReceiveValue(uris)
    }

    Box(modifier = modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val browser = WebView(ctx)
                browser.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                browser.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    // 站点会把带 `; wv` 的 UA 当成「不受支持的内嵌浏览器」而拒绝登录。
                    userAgentString = userAgentString.replace("; wv", "")
                }
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    // 第三个参数需要 WebView 实例，不能传 apply 里的 this（那是 CookieManager）。
                    setAcceptThirdPartyCookies(browser, true)
                }
                browser.apply {
                    // 不向页面暴露任何原生对象（无 addJavascriptInterface）。
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean = openOutsideIfNeeded(ctx, request.url)

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            errorText = null
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            progress = 100
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                errorText = error?.description?.toString()?.takeIf { it.isNotBlank() }
                                    ?: "网页加载失败"
                            }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }

                        override fun onShowFileChooser(
                            view: WebView?,
                            callback: ValueCallback<Array<Uri>>?,
                            params: FileChooserParams?,
                        ): Boolean {
                            val intent = params?.createIntent() ?: return false
                            // 系统选择器前必须清空上一个回调，避免泄漏。
                            pendingFileCallback.value?.onReceiveValue(emptyArray())
                            pendingFileCallback.value = callback
                            return runCatching {
                                fileChooser.launch(intent)
                                true
                            }.getOrElse { false }
                        }
                    }
                    webView = this
                }.also { view ->
                    val state = savedState.value
                    if (state != null) runCatching { view.restoreState(state) }
                    else view.loadUrl(DEEPSEEK_HOME)
                }
            },
            onRelease = { view ->
                runCatching {
                    savedState.value = Bundle().also { view.saveState(it) }
                    view.loadUrl("about:blank")
                    view.stopLoading()
                    view.destroy()
                }
                pendingFileCallback.value = null
                if (webView === view) webView = null
            },
        )

        if (errorText == null && progress in 1..99) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(colors.bg),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress / 100f)
                        .height(2.dp)
                        .background(colors.primary),
                )
            }
        }

        errorText?.let { message ->
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(12.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.md))
                    .background(colors.warning50)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text("网页加载失败：$message", style = Tokens.Type.meta, color = colors.warningFg)
                Text(
                    "重新加载",
                    style = Tokens.Type.chip,
                    color = colors.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.sm))
                        .clickable {
                            errorText = null
                            webView?.reload()
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }

    // 外部请求刷新（复制提示词后回到对话页 / 顶部刷新按钮）。
    val currentToken by rememberUpdatedState(reloadToken)
    var lastToken by remember { mutableStateOf(reloadToken) }
    DisposableEffect(reloadToken) {
        if (reloadToken != lastToken) {
            lastToken = reloadToken
            errorText = null
            webView?.reload()
        }
        onDispose { }
    }
    DisposableEffect(Unit) {
        onDispose {
            // 把内存中的 cookie 落盘，保证下次冷启动仍是登录态。
            runCatching { CookieManager.getInstance().flush() }
        }
    }
}

/**
 * 站内链接交给 WebView 自己加载；站外链接丢给系统浏览器；
 * 非 http(s) 的 scheme（`intent://`、`mailto:`、各类 App 唤起）一律丢弃。
 */
private fun openOutsideIfNeeded(context: Context, uri: Uri): Boolean {
    val scheme = uri.scheme?.lowercase().orEmpty()
    if (scheme != "http" && scheme != "https") return true
    val host = uri.host?.lowercase().orEmpty()
    if (host == "deepseek.com" || host.endsWith(".deepseek.com")) return false
    return runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrElse { error -> error !is ActivityNotFoundException }
}
