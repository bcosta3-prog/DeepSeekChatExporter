package com.deepseek.exporter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.text.format.DateFormat
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.deepseek.exporter.databinding.ActivityMainBinding
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isExtracting = false
    private var lastExportTime = 0L
    private val STORAGE_PERMISSION_CODE = 101
    private val EXPORT_COOLDOWN_MS = 2000L
    private val MAX_TOTAL_SIZE = 50_000_000L // 50MB
    private val MAX_MESSAGE_SIZE = 1_000_000 // 1MB per message
    private val MAX_MESSAGE_COUNT = 10000
    private val EXTRACTION_TIMEOUT_MS = 30000L // 30 seconds
    private lateinit var extractionHandler: Handler
    
    companion object {
        private const val TAG = "DeepSeekExporter"
        private val ALLOWED_DOMAINS = listOf(
            "chat.deepseek.com",
            "www.deepseek.com",
            "deepseek.com"
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Prevent screenshots and screen recording
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        
        extractionHandler = Handler(Looper.getMainLooper())
        
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        setupListeners()
        handleIntent(intent)
        
        showWelcomeMessage()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Cancel any pending timeouts
        extractionHandler.removeCallbacksAndMessages(null)
        
        // Secure cleanup
        binding.webView.apply {
            clearCache(true)
            clearHistory()
            clearFormData()
            clearSslPreferences()
            destroy()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        try {
            when (intent.action) {
                Intent.ACTION_VIEW -> {
                    val uri = intent.data
                    if (uri != null) {
                        val url = uri.toString()
                        if (isValidDeepSeekUrl(url)) {
                            binding.urlInput.setText(url)
                            loadUrl(url)
                        } else {
                            showToast("Only DeepSeek URLs are allowed")
                        }
                    }
                }
                Intent.ACTION_SEND -> {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (sharedText != null && isValidDeepSeekUrl(sharedText)) {
                        binding.urlInput.setText(sharedText)
                        loadUrl(sharedText)
                    } else if (sharedText != null) {
                        showToast("Only DeepSeek URLs are allowed")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Intent handling failed", e)
            showToast("Error processing link")
        }
    }

    private fun isValidDeepSeekUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase() ?: return false
            ALLOWED_DOMAINS.any { host == it || host.endsWith(".$it") }
        } catch (e: Exception) {
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webSettings = binding.webView.settings
        
        // Essential settings
        webSettings.javaScriptEnabled = true
        webSettings.domStorageEnabled = true
        
        // SECURITY HARDENING
        webSettings.allowFileAccess = false
        webSettings.allowContentAccess = false
        
        @Suppress("DEPRECATION")
        webSettings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        webSettings.allowUniversalAccessFromFileURLs = false
        
        webSettings.databaseEnabled = false
        
        @Suppress("DEPRECATION")
        webSettings.saveFormData = false
        @Suppress("DEPRECATION")
        webSettings.savePassword = false
        
        webSettings.javaScriptCanOpenWindowsAutomatically = false
        webSettings.cacheMode = WebSettings.LOAD_NO_CACHE
        
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, false)
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webSettings.safeBrowsingEnabled = true
        }
        
        // User agent
        webSettings.userAgentString = "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36"
        
        // Performance settings
        webSettings.loadWithOverviewMode = true
        webSettings.useWideViewPort = true
        webSettings.builtInZoomControls = true
        webSettings.displayZoomControls = false
        webSettings.setSupportZoom(true)
        webSettings.defaultTextEncodingName = "utf-8"
        webSettings.loadsImagesAutomatically = true
        webSettings.mediaPlaybackRequiresUserGesture = true

        // SECURE WebViewClient
        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.progressBar.visibility = View.GONE
                binding.extractButton.isEnabled = true
                Log.d(TAG, "Page loaded: ${Uri.parse(url ?: "").host}")
                
                // Inject Content Security Policy
                view?.evaluateJavascript("""
                    (function() {
                        const meta = document.createElement('meta');
                        meta.httpEquiv = 'Content-Security-Policy';
                        meta.content = "default-src 'self' https://chat.deepseek.com https://www.deepseek.com; script-src 'self' 'unsafe-inline' https://chat.deepseek.com; style-src 'self' 'unsafe-inline'; connect-src 'self' https://chat.deepseek.com; img-src 'self' data: https:;";
                        document.head.appendChild(meta);
                    })();
                """.trimIndent(), null)
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                if (isPinningActive()) {
                    // Pinning active - block insecure connections
                    Log.e(TAG, "SSL Error with active pinning: ${error?.url}")
                    handler?.cancel()
                    showToast("Connection not secure")
                } else {
                    // Pinning expired - allow with warning
                    Log.w(TAG, "SSL Error after pinning expired: ${error?.url}")
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Security Notice")
                        .setMessage("App security needs updating. Please update from Play Store.")
                        .setPositiveButton("Continue Anyway") { _, _ ->
                            handler?.proceed()
                        }
                        .setNegativeButton("Cancel") { _, _ ->
                            handler?.cancel()
                            showToast("Connection cancelled")
                        }
                        .show()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                binding.progressBar.visibility = View.GONE
                Log.e(TAG, "WebView error: ${error?.description}")
                showToast("Error loading page")
            }
            
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                val uri = Uri.parse(url)
                val host = uri.host?.lowercase() ?: ""
                
                // Block all non-DeepSeek navigation
                if (!ALLOWED_DOMAINS.any { host == it || host.endsWith(".$it") }) {
                    Log.w(TAG, "Blocked navigation to: $host")
                    showToast("Navigation blocked for security")
                    return true
                }
                
                return false
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                if (newProgress == 100) {
                    binding.progressBar.visibility = View.GONE
                } else {
                    binding.progressBar.visibility = View.VISIBLE
                }
            }
            
            override fun onPermissionRequest(request: PermissionRequest?) {
                // Block all permission requests
                request?.deny()
                Log.w(TAG, "Blocked permission request")
            }
        }
    }

    private fun setupListeners() {
        binding.loadButton.setOnClickListener {
            val url = binding.urlInput.text.toString().trim()
            if (url.isNotEmpty()) {
                loadUrl(url)
            } else {
                showToast("Please enter a DeepSeek URL")
            }
        }

        binding.extractButton.setOnClickListener {
            if (checkStoragePermission()) {
                showExportFormatDialog()
            }
        }
        
        binding.extractButton.setOnLongClickListener {
            quickExtractToClipboard()
            true
        }
    }

    private fun loadUrl(url: String) {
        try {
            var finalUrl = url
            if (!url.startsWith("http")) {
                finalUrl = "https://$url"
            }
            
            // SECURITY: Validate URL before loading
            if (!isValidDeepSeekUrl(finalUrl)) {
                showToast("Only DeepSeek URLs are allowed")
                return
            }
            
            val uri = Uri.parse(finalUrl)
            Log.d(TAG, "Loading validated URL: ${uri.host}")
            
            binding.webView.loadUrl(finalUrl)
            binding.extractButton.isEnabled = false
            
        } catch (e: Exception) {
            Log.e(TAG, "URL loading failed", e)
            showToast("Invalid URL")
        }
    }

    private fun checkStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            true
        } else if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            true
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                STORAGE_PERMISSION_CODE
            )
            false
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_CODE &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            showExportFormatDialog()
        } else {
            showToast("Storage permission is required to save files")
        }
    }

    private fun showExportFormatDialog() {
        val formats = arrayOf("PDF", "Markdown (.md)", "Plain Text (.txt)", "HTML")
        AlertDialog.Builder(this)
            .setTitle("Export Format")
            .setItems(formats) { _, which ->
                when (which) {
                    0 -> extractConversation { createPDFFromData(it) }
                    1 -> extractConversation { exportToMarkdown(it) }
                    2 -> extractConversation { exportToPlainText(it) }
                    3 -> extractConversation { exportToHTML(it) }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    
    private fun extractConversation(onSuccess: (JSONObject) -> Unit) {
        // RATE LIMITING
        val now = System.currentTimeMillis()
        if (now - lastExportTime < EXPORT_COOLDOWN_MS) {
            showToast("Please wait before exporting again")
            return
        }
        
        // MEMORY CHECK
        if (!checkMemoryPressure()) {
            showToast("Low memory - try again later")
            return
        }
        
        if (isExtracting) return
        lastExportTime = now
        isExtracting = true
        binding.progressBar.visibility = View.VISIBLE
        
        // SET TIMEOUT
        val timeoutRunnable = Runnable {
            if (isExtracting) {
                binding.progressBar.visibility = View.GONE
                isExtracting = false
                showToast("Export timeout - page too large")
                Log.w(TAG, "Extraction timeout after 30s")
            }
        }
        extractionHandler.postDelayed(timeoutRunnable, EXTRACTION_TIMEOUT_MS)
        
        val extractionScript = """
            (function() {
                const extractWithRetry = async () => {
                    const wait = (ms) => new Promise(r => setTimeout(r, ms));
                    
                    // SECURE: Limit scroll attempts
                    let lastHeight = 0;
                    for (let i = 0; i < 10; i++) { // Reduced from 20
                        window.scrollTo(0, document.body.scrollHeight);
                        await wait(300);
                        if (document.body.scrollHeight === lastHeight) break;
                        lastHeight = document.body.scrollHeight;
                    }
                    
                    const selectors = [
                        'article',
                        '[class*="message"]',
                        '[class*="chat"]',
                        '.prose',
                        'div[role="document"]'
                    ];
                    
                    let messages = [];
                    for (const selector of selectors) {
                        const elements = document.querySelectorAll(selector);
                        if (elements.length >= 2) {
                            elements.forEach((el, idx) => {
                                const text = el.innerText.trim();
                                if (text && text.length > 10) {
                                    let role = 'unknown';
                                    if (idx % 2 === 0) role = 'user';
                                    else role = 'assistant';
                                    
                                    if (text.includes('DeepSeek') || text.includes('AI:')) role = 'assistant';
                                    if (text.includes('You:') || text.includes('User:')) role = 'user';
                                    
                                    messages.push({
                                        index: idx,
                                        role: role,
                                        content: text,
                                        timestamp: new Date().toISOString()
                                    });
                                }
                            });
                            break;
                        }
                    }
                    
                    if (messages.length < 2) {
                        const allText = document.body.innerText;
                        const lines = allText.split('\n').filter(line => 
                            line.trim().length > 20
                        );
                        messages = lines.slice(0, 1000).map((line, idx) => ({
                            index: idx,
                            role: idx % 2 === 0 ? 'user' : 'assistant',
                            content: line.trim(),
                            timestamp: new Date().toISOString()
                        }));
                    }
                    
                    // SECURE: Limit data returned
                    messages = messages.slice(0, 1000);
                    
                    return {
                        metadata: {
                            title: document.title.substring(0, 200),
                            url: window.location.href,
                            extractedAt: new Date().toISOString(),
                            totalMessages: messages.length
                        },
                        messages: messages
                    };
                };
                return extractWithRetry();
            })();
        """.trimIndent()
        
        binding.webView.evaluateJavascript(extractionScript) { result ->
            extractionHandler.removeCallbacks(timeoutRunnable)
            
            try {
                // SECURE: Validate and sanitize result
                if (result == null || result == "null") {
                    throw Exception("No data returned")
                }
                
                if (result.length > 10_000_000) { // 10MB limit
                    throw Exception("Response too large")
                }
                
                // Sanitize the result
                val sanitized = result.trim()
                    .removePrefix("\"")
                    .removeSuffix("\"")
                    .replace("\\\"", "\"")
                    .replace("\\n", "\n")
                    .replace("\\r", "")
                    .replace("\\t", "")
                
                val json = JSONObject(sanitized)
                
                // Validate structure
                if (!json.has("metadata") || !json.has("messages")) {
                    throw Exception("Invalid data structure")
                }
                
                // SECURE: Validate conversation data
                if (!validateConversationData(json)) {
                    throw Exception("Data validation failed")
                }
                
                onSuccess(json)
                
            } catch (e: Exception) {
                Log.e(TAG, "Extraction failed", e)
                binding.progressBar.visibility = View.GONE
                isExtracting = false
                showToast("Extraction failed")
            }
        }
    }
    
    private fun validateConversationData(data: JSONObject): Boolean {
        return try {
            val messages = data.getJSONArray("messages")
            
            // Limit number of messages
            if (messages.length() > MAX_MESSAGE_COUNT) {
                Log.w(TAG, "Too many messages: ${messages.length()}")
                return false
            }
            
            var totalSize = 0L
            for (i in 0 until messages.length()) {
                val msg = messages.getJSONObject(i)
                val content = msg.optString("content", "")
                
                // Limit individual message size
                if (content.length > MAX_MESSAGE_SIZE) {
                    Log.w(TAG, "Message too large: ${content.length}")
                    return false
                }
                
                totalSize += content.length
                
                // Limit total conversation size
                if (totalSize > MAX_TOTAL_SIZE) {
                    Log.w(TAG, "Total size too large: $totalSize")
                    return false
                }
                
                // Validate role
                val role = msg.optString("role", "")
                if (role !in listOf("user", "assistant", "unknown")) {
                    Log.w(TAG, "Invalid role: $role")
                    return false
                }
            }
            
            true
        } catch (e: Exception) {
            Log.e(TAG, "Validation failed", e)
            false
        }
    }
    
    private fun createPDFFromData(conversationData: JSONObject) {
        try {
            val metadata = conversationData.getJSONObject("metadata")
            val messages = conversationData.getJSONArray("messages")
            
            val document = PdfDocument()
            val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
            var page = document.startPage(pageInfo)
            val canvas = page.canvas
            
            val isDark = resources.configuration.uiMode and 
                         Configuration.UI_MODE_NIGHT_MASK == 
                         Configuration.UI_MODE_NIGHT_YES
            
            if (isDark) {
                canvas.drawColor(Color.parseColor("#1a1a1a"))
            }
            
            val paint = android.graphics.Paint().apply {
                isAntiAlias = true
                color = if (isDark) Color.WHITE else Color.BLACK
            }
            
            paint.textSize = 18f
            canvas.drawText("DeepSeek Conversation Export", 40f, 50f, paint)
            
            paint.textSize = 12f
            val safeTitle = sanitizeText(metadata.optString("title", ""), 100)
            canvas.drawText("Title: $safeTitle", 40f, 80f, paint)
            canvas.drawText("Exported: ${DateFormat.format("yyyy-MM-dd HH:mm", Date())}", 40f, 100f, paint)
            val safeUrl = sanitizeText(metadata.optString("url", ""), 200)
            canvas.drawText("URL: $safeUrl", 40f, 120f, paint)
            
            var yPosition = 150f
            paint.textSize = 11f
            
            for (i in 0 until messages.length()) {
                val message = messages.getJSONObject(i)
                val role = message.getString("role")
                val content = sanitizeText(message.getString("content"), 10000)
                
                paint.color = when (role) {
                    "user" -> Color.BLUE
                    "assistant" -> Color.GREEN
                    else -> Color.GRAY
                }
                
                canvas.drawText("${role.uppercase()}:", 40f, yPosition, paint)
                yPosition += 20f
                
                paint.color = if (isDark) Color.WHITE else Color.BLACK
                val wrappedText = wrapText(content, paint, 515f)
                
                for (line in wrappedText) {
                    if (yPosition > 800f) {
                        document.finishPage(page)
                        page = document.startPage(pageInfo)
                        yPosition = 50f
                    }
                    canvas.drawText(line, 60f, yPosition, paint)
                    yPosition += 20f
                }
                yPosition += 20f
            }
            
            paint.color = if (isDark) Color.LTGRAY else Color.DKGRAY
            paint.textSize = 10f
            canvas.drawText("Exported with DeepSeek Chat Exporter", 40f, 820f, paint)
            
            document.finishPage(page)
            
            val fileName = sanitizeFileName("DeepSeek_Export_${System.currentTimeMillis()}.pdf")
            val file = File(getExportDirectory(), fileName)
            
            // SECURE: Set file permissions
            file.createNewFile()
            file.setReadable(true, true)
            file.setWritable(true, true)
            
            document.writeTo(FileOutputStream(file))
            document.close()
            
            showExportSuccess(file, "PDF")
            
        } catch (e: Exception) {
            Log.e(TAG, "PDF creation failed", e)
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("PDF creation failed")
            createPDFViaPrint()
        }
    }
    
    private fun exportToMarkdown(conversationData: JSONObject) {
        try {
            val metadata = conversationData.getJSONObject("metadata")
            val messages = conversationData.getJSONArray("messages")
            
            val sb = StringBuilder()
            sb.append("# DeepSeek Conversation Export\n\n")
            sb.append("**Exported:** ${DateFormat.format("yyyy-MM-dd HH:mm", Date())}\n")
            val safeUrl = sanitizeText(metadata.optString("url", ""), 200)
            sb.append("**URL:** $safeUrl\n")
            sb.append("**Messages:** ${metadata.getInt("totalMessages")}\n\n")
            sb.append("---\n\n")
            
            for (i in 0 until messages.length()) {
                val msg = messages.getJSONObject(i)
                val role = msg.getString("role").replaceFirstChar { it.uppercase() }
                val content = sanitizeText(msg.getString("content"), 10000)
                
                sb.append("## **$role**\n\n")
                sb.append("$content\n\n")
                sb.append("---\n\n")
            }
            
            sb.append("\n*Exported with DeepSeek Chat Exporter*\n")
            
            val fileName = sanitizeFileName("DeepSeek_${System.currentTimeMillis()}.md")
            val file = File(getExportDirectory(), fileName)
            file.writeText(sb.toString())
            
            showExportSuccess(file, "Markdown")
            
        } catch (e: Exception) {
            Log.e(TAG, "Markdown export failed", e)
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("Markdown export failed")
        }
    }
    
    private fun exportToPlainText(conversationData: JSONObject) {
        try {
            val metadata = conversationData.getJSONObject("metadata")
            val messages = conversationData.getJSONArray("messages")
            
            val sb = StringBuilder()
            sb.append("DEEPSEEK CONVERSATION EXPORT\n")
            sb.append("=".repeat(50) + "\n\n")
            val safeTitle = sanitizeText(metadata.optString("title", ""), 100)
            sb.append("Title: $safeTitle\n")
            val safeUrl = sanitizeText(metadata.optString("url", ""), 200)
            sb.append("URL: $safeUrl\n")
            sb.append("Exported: ${DateFormat.format("yyyy-MM-dd HH:mm", Date())}\n")
            sb.append("Total Messages: ${metadata.getInt("totalMessages")}\n\n")
            sb.append("=".repeat(50) + "\n\n")
            
            for (i in 0 until messages.length()) {
                val msg = messages.getJSONObject(i)
                val role = msg.getString("role").uppercase()
                val content = sanitizeText(msg.getString("content"), 10000)
                
                sb.append("[$role]\n")
                sb.append("-".repeat(role.length + 2) + "\n")
                sb.append("$content\n\n")
            }
            
            sb.append("\nExported with DeepSeek Chat Exporter\n")
            
            val fileName = sanitizeFileName("DeepSeek_${System.currentTimeMillis()}.txt")
            val file = File(getExportDirectory(), fileName)
            file.writeText(sb.toString())
            
            showExportSuccess(file, "Text")
            
        } catch (e: Exception) {
            Log.e(TAG, "Text export failed", e)
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("Text export failed")
        }
    }
    
    private fun exportToHTML(conversationData: JSONObject) {
        try {
            val metadata = conversationData.getJSONObject("metadata")
            val messages = conversationData.getJSONArray("messages")
            
            val isDark = resources.configuration.uiMode and 
                         Configuration.UI_MODE_NIGHT_MASK == 
                         Configuration.UI_MODE_NIGHT_YES
            
            val safeTitle = escapeHtml(sanitizeText(metadata.optString("title", ""), 100))
            val safeUrl = escapeHtml(sanitizeText(metadata.optString("url", ""), 200))
            
            val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="UTF-8">
                <title>${safeTitle} - DeepSeek Export</title>
                <style>
                    body { font-family: Arial, sans-serif; line-height: 1.6; margin: 20px; 
                           background: ${if (isDark) "#1a1a1a" else "#ffffff"};
                           color: ${if (isDark) "#e0e0e0" else "#333333"} }
                    .header { border-bottom: 2px solid ${if (isDark) "#444" else "#ccc"}; 
                              padding-bottom: 20px; margin-bottom: 30px; }
                    .message { border-left: 4px solid; padding: 15px; margin: 20px 0; 
                               background: ${if (isDark) "#2a2a2a" else "#f8f9fa"}; }
                    .user { border-color: #4285f4; }
                    .assistant { border-color: #34a853; }
                    .footer { margin-top: 40px; padding-top: 20px; 
                              border-top: 1px solid ${if (isDark) "#444" else "#ccc"}; 
                              font-size: 0.9em; color: ${if (isDark) "#888" else "#666"}; }
                </style>
            </head>
            <body>
                <div class="header">
                    <h1>${safeTitle}</h1>
                    <p><strong>URL:</strong> ${safeUrl}</p>
                    <p><strong>Exported:</strong> ${DateFormat.format("yyyy-MM-dd HH:mm", Date())}</p>
                </div>
                
                ${(0 until messages.length()).joinToString("\n") { i ->
                    val msg = messages.getJSONObject(i)
                    val role = msg.getString("role")
                    val content = escapeHtml(sanitizeText(msg.getString("content"), 10000))
                    
                    """
                    <div class="message $role">
                        <strong>${role.replaceFirstChar { it.uppercase() }}</strong>
                        <div>$content</div>
                    </div>
                    """
                }}
                
                <div class="footer">
                    <p>Exported with DeepSeek Chat Exporter</p>
                </div>
            </body>
            </html>
            """.trimIndent()
            
            val fileName = sanitizeFileName("DeepSeek_${System.currentTimeMillis()}.html")
            val file = File(getExportDirectory(), fileName)
            file.writeText(html)
            
            showExportSuccess(file, "HTML")
            
        } catch (e: Exception) {
            Log.e(TAG, "HTML export failed", e)
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("HTML export failed")
        }
    }
    
    private fun createPDFViaPrint() {
        try {
            val printManager = getSystemService(PRINT_SERVICE) as PrintManager
            val jobName = "DeepSeek Export - ${DateFormat.format("yyyy-MM-dd", Date())}"
            val printAdapter = binding.webView.createPrintDocumentAdapter(jobName)
            printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
            
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("Using system print")
        } catch (e: Exception) {
            Log.e(TAG, "Print failed", e)
            binding.progressBar.visibility = View.GONE
            isExtracting = false
            showToast("Export failed")
        }
    }
    
    private fun quickExtractToClipboard() {
        // RATE LIMITING for clipboard too
        val now = System.currentTimeMillis()
        if (now - lastExportTime < EXPORT_COOLDOWN_MS) {
            showToast("Please wait before exporting again")
            return
        }
        lastExportTime = now
        
        binding.webView.evaluateJavascript("""
            (function() {
                const text = document.body.innerText;
                return text.length > 10000 ? text.substring(0, 10000) + "..." : text;
            })();
        """.trimIndent()) { result ->
            try {
                if (result != null && result != "null") {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    val sanitized = result.trim()
                        .removePrefix("\"")
                        .removeSuffix("\"")
                        .replace("\\\"", "\"")
                        .replace("\\n", "\n")
                    val clip = ClipData.newPlainText("DeepSeek Chat", sanitized)
                    clipboard.setPrimaryClip(clip)
                    showToast("Copied to clipboard")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Clipboard copy failed", e)
                showToast("Clipboard copy failed")
            }
        }
    }
    
    // SECURITY UTILITY FUNCTIONS
    
    private fun sanitizeText(text: String, maxLength: Int): String {
        return buildString(capacity = minOf(text.length, maxLength)) {
            for (char in text.take(maxLength)) {
                if (char.code in 0x20..0x7E || char == '\n' || char == '\r' || char == '\t') {
                    append(char)
                }
            }
        }
    }
    
    private fun sanitizeFileName(name: String): String {
        return name
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .take(100)
            .ifEmpty { "export" }
    }
    
    private fun escapeHtml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
            .replace("\n", "<br>")
    }
    
    private fun wrapText(text: String, paint: android.graphics.Paint, maxWidth: Float): List<String> {
        val lines = mutableListOf<String>()
        val words = text.split(" ")
        var currentLine = ""
        
        for (word in words) {
            val testLine = if (currentLine.isEmpty()) word else "$currentLine $word"
            if (paint.measureText(testLine) <= maxWidth) {
                currentLine = testLine
            } else {
                if (currentLine.isNotEmpty()) {
                    lines.add(currentLine)
                }
                currentLine = word
            }
        }
        
        if (currentLine.isNotEmpty()) {
            lines.add(currentLine)
        }
        
        return lines
    }
    
    private fun getExportDirectory(): File {
        // SECURE: Use app-private directory
        return File(filesDir, "DeepSeek Exports").apply {
            mkdirs()
            setReadable(true, true)
            setWritable(true, true)
        }
    }
    
    private fun calculateFileHash(file: File): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    digest.update(buffer, 0, bytesRead)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Hash calculation failed", e)
            "N/A"
        }
    }
    
    private fun showExportSuccess(file: File, format: String) {
        binding.progressBar.visibility = View.GONE
        isExtracting = false
        
        val hash = calculateFileHash(file)
        val hashDisplay = if (hash.length > 16) "${hash.take(8)}...${hash.takeLast(8)}" else hash
        
        AlertDialog.Builder(this)
            .setTitle("Export Successful!")
            .setMessage("""
                $format file saved:
                ${file.name}
                
                Integrity: $hashDisplay
            """.trimIndent())
            .setPositiveButton("Open") { _, _ ->
                openFile(file)
            }
            .setNegativeButton("Share") { _, _ ->
                shareFile(file)
            }
            .setNeutralButton("Clear Data") { _, _ ->
                clearAllData()
            }
            .show()
    }
    
    private fun openFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, getMimeType(file.extension))
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "File open failed", e)
            showToast("No app to open this file")
        }
    }
    
    private fun shareFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val shareIntent = Intent().apply {
                action = Intent.ACTION_SEND
                type = getMimeType(file.extension)
                putExtra(Intent.EXTRA_STREAM, uri)
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            
            startActivity(Intent.createChooser(shareIntent, "Share Export"))
        } catch (e: Exception) {
            Log.e(TAG, "File share failed", e)
            showToast("Sharing failed")
        }
    }
    
    private fun getMimeType(extension: String): String {
        return when (extension.lowercase(Locale.ROOT)) {
            "pdf" -> "application/pdf"
            "md" -> "text/markdown"
            "html", "htm" -> "text/html"
            else -> "text/plain"
        }
    }
    
    private fun showToast(message: String) {
        // SECURE: Limit toast length
        val safeMessage = message.take(200)
        Toast.makeText(this, safeMessage, Toast.LENGTH_SHORT).show()
    }
    
    private fun checkMemoryPressure(): Boolean {
        val runtime = Runtime.getRuntime()
        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
        val maxMemory = runtime.maxMemory()
        val percentUsed = (usedMemory.toDouble() / maxMemory.toDouble()) * 100
        
        if (percentUsed > 85) {
            Log.w(TAG, "Memory pressure: ${percentUsed}%")
            return false
        }
        return true
    }
    
    private fun clearAllData() {
        AlertDialog.Builder(this)
            .setTitle("Clear All Data?")
            .setMessage("This will delete all exported files and reset the app.")
            .setPositiveButton("Clear") { _, _ ->
                try {
                    // Clear exports
                    getExportDirectory().deleteRecursively()
                    
                    // Clear WebView data
                    binding.webView.clearCache(true)
                    binding.webView.clearHistory()
                    CookieManager.getInstance().removeAllCookies(null)
                    
                    // Clear preferences
                    getSharedPreferences("app_prefs", MODE_PRIVATE)
                        .edit().clear().apply()
                    
                    showToast("All data cleared")
                    binding.urlInput.setText("")
                    binding.extractButton.isEnabled = false
                } catch (e: Exception) {
                    Log.e(TAG, "Data clear failed", e)
                    showToast("Clear failed")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    
    private fun showWelcomeMessage() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("welcome_shown", false)) {
            val dialog = AlertDialog.Builder(this)
                .setTitle("Welcome to DeepSeek Exporter")
                .setMessage("""
                    Export your DeepSeek chats securely.
                    
                    • URL validation ensures only DeepSeek.com is accessed
                    • All processing happens locally on your device
                    • No data is sent to external servers
                    • Rate-limited for security
                    
                    For security reasons, this app prevents screenshots.
                    
                    This app is free and open source.
                    If you find it useful, consider supporting development!
                """.trimIndent())
                .setPositiveButton("Get Started") { _, _ ->
                    prefs.edit().putBoolean("welcome_shown", true).apply()
                }
            
            if (!isLikelyChineseUser()) {
                dialog.setNeutralButton("☕ Support Development") { _, _ ->
                    openDonationLink()
                    prefs.edit().putBoolean("welcome_shown", true).apply()
                }
            }
            
            dialog.show()
        }
    }
    
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }
    
    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_about -> {
                showAboutDialog()
                true
            }
            R.id.menu_privacy -> {
                openPrivacyPolicy()
                true
            }
            R.id.menu_donate -> {
                openDonationLink()
                true
            }
            R.id.menu_security -> {
                showSecurityInfo()
                true
            }
            R.id.menu_clear -> {
                clearAllData()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
    
    private fun showAboutDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle("About DeepSeek Exporter")
            .setMessage("""
                Version 1.0 (Secure Edition)
                
                Features:
                • Export DeepSeek chats to multiple formats
                • Local processing only
                • No data collection
                • Privacy focused
                
                This is an unofficial tool.
                Not affiliated with DeepSeek.
                
                If you find this app useful,
                consider supporting development.
            """.trimIndent())
            .setPositiveButton("OK", null)
            .setNeutralButton("Privacy Policy") { _, _ ->
                openPrivacyPolicy()
            }
        
        if (!isLikelyChineseUser()) {
            dialog.setNegativeButton("☕ Support Development") { _, _ ->
                openDonationLink()
            }
        }
        
        dialog.show()
    }
    
    private fun showSecurityInfo() {
        AlertDialog.Builder(this)
            .setTitle("Security Features")
            .setMessage("""
                Implemented Security:
                • URL whitelist validation
                • Certificate pinning
                • Input size limiting
                • SSL error protection
                • Content Security Policy
                • Rate limiting
                • Secure file handling
                • Screenshot prevention
                • Memory pressure monitoring
                • File integrity hashes
                
                All data stays on your device.
            """.trimIndent())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun isPinningActive(): Boolean {
        val expirationDate = try {
            val formatter = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
            formatter.parse(BuildConfig.PIN_EXPIRY_DATE)
        } catch (e: Exception) {
            Calendar.getInstance().apply {
                set(2026, Calendar.DECEMBER, 31)
            }.time
        }
        return Date().before(expirationDate)
    }

    private fun openPrivacyPolicy() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.PRIVACY_POLICY_URL))
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open privacy policy", e)
            showToast("Could not open privacy policy")
        }
    }

    private fun openDonationLink() {
        val donationUrl = if (isLikelyChineseUser()) {
            "https://github.com/sponsors/bcosta3-prog?preview=true" 
        } else {
            BuildConfig.DONATION_URL
        }
        
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(donationUrl))
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open donation link", e)
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Donation Link", donationUrl)
            clipboard.setPrimaryClip(clip)
            showToast("Donation link copied to clipboard")
        }
    }

    private fun isLikelyChineseUser(): Boolean {
        return try {
            val locale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                resources.configuration.locales[0]
            } else {
                @Suppress("DEPRECATION")
                resources.configuration.locale
            }
            locale.country.equals("CN", ignoreCase = true) ||
            locale.language.equals("zh", ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }
}
