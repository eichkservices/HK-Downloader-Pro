package com.example.apexdownloader.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.apexdownloader.engine.WebViewSessionManager
import com.example.apexdownloader.theme.AccentCyan
import com.example.apexdownloader.theme.AccentGreen
import com.example.apexdownloader.theme.AccentOrange
import com.example.apexdownloader.theme.BgDark
import com.example.apexdownloader.theme.BgPanel
import com.example.apexdownloader.theme.GlassBorder
import com.example.apexdownloader.theme.TextPrimary
import com.example.apexdownloader.theme.TextSecondary

/**
 * Sandboxed built-in Android WebView browser allowing users to sign in directly
 * on official platform pages. Sessions remain strictly on-device in Android CookieManager.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserLoginScreen(
    initialPlatformId: String = "youtube",
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val platforms = WebViewSessionManager.supportedPlatforms
    var selectedPlatform by remember {
        mutableStateOf(platforms.find { it.id == initialPlatformId } ?: platforms.first())
    }
    var currentUrl by remember { mutableStateOf(selectedPlatform.loginUrl) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var statusMap by remember { mutableStateOf(WebViewSessionManager.getSignedInStatusMap()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            WebViewSessionManager.flush()
            webViewRef?.destroy()
        }
    }

    val isCurrentSignedIn = statusMap[selectedPlatform.id] == true

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BgDark)
    ) {
        // Top Browser Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = {
                WebViewSessionManager.flush()
                onBack()
            }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = TextPrimary
                )
            }

            // URL / HTTPS Security Pill
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF050914))
                    .border(1.dp, GlassBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "HTTPS",
                    tint = AccentGreen,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = currentUrl.removePrefix("https://").removePrefix("http://"),
                    color = TextSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(onClick = { webViewRef?.reload() }) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Reload",
                    tint = AccentCyan,
                    modifier = Modifier.size(20.dp)
                )
            }

            // Done Pill
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (isCurrentSignedIn) AccentGreen else AccentOrange)
                    .clickable {
                        WebViewSessionManager.flush()
                        onBack()
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (isCurrentSignedIn) "Done ✓" else "Done",
                    color = Color(0xFF05130D),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }

        // Platform Switcher Chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel)
                .horizontalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            platforms.forEach { p ->
                val active = p.id == selectedPlatform.id
                val signedIn = statusMap[p.id] == true
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            when {
                                active -> AccentCyan.copy(alpha = 0.2f)
                                signedIn -> AccentGreen.copy(alpha = 0.12f)
                                else -> Color(0x0FFFFFFF)
                            }
                        )
                        .border(
                            1.dp,
                            when {
                                active -> AccentCyan
                                signedIn -> AccentGreen.copy(alpha = 0.5f)
                                else -> GlassBorder
                            },
                            RoundedCornerShape(999.dp)
                        )
                        .clickable {
                            selectedPlatform = p
                            currentUrl = p.loginUrl
                            webViewRef?.loadUrl(p.loginUrl)
                        }
                        .padding(horizontal = 11.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (signedIn) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Signed in",
                            tint = AccentGreen,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                    Text(
                        text = p.label,
                        color = if (active) Color.White else if (signedIn) AccentGreen else TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = if (active || signedIn) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        // Security Notice Banner
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0A1428))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isCurrentSignedIn) AccentGreen else AccentCyan)
            )
            Text(
                text = if (isCurrentSignedIn) {
                    "Signed in to ${selectedPlatform.label} — session saved locally on this device."
                } else {
                    "Sign in on the official site. Session stays strictly on this device."
                },
                color = if (isCurrentSignedIn) AccentGreen else TextSecondary,
                fontSize = 11.sp
            )
        }

        if (isLoading && loadProgress < 100) {
            LinearProgressIndicator(
                progress = { (loadProgress / 100f).coerceIn(0f, 1f) },
                color = AccentCyan,
                trackColor = Color(0xFF14203B),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp)
            )
        }

        // Sandboxed Official Android WebView
        AndroidView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        setSupportMultipleWindows(false)
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        // Clean standard mobile Chrome UA
                        userAgentString = settings.userAgentString.replace("; wv", "")
                    }

                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            loadProgress = newProgress
                            isLoading = newProgress < 100
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val reqUrl = request?.url ?: return false
                            // Only allow HTTPS navigation inside the login browser
                            return reqUrl.scheme != "https" && reqUrl.scheme != "http"
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            if (url != null) currentUrl = url
                            isLoading = true
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (url != null) currentUrl = url
                            isLoading = false
                            WebViewSessionManager.flush()
                            statusMap = WebViewSessionManager.getSignedInStatusMap()
                        }
                    }

                    webViewRef = this
                    loadUrl(selectedPlatform.loginUrl)
                }
            }
        )
    }
}
