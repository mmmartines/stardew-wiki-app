package com.stardew.wikipt

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import org.json.JSONObject

class ArticleActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ANCHOR = "anchor"
        const val EXTRA_SRC = "src"
        private const val WEEK = 7L * 24 * 3600 * 1000

        /** [src] = wiki da página (código do mod, ou idioma da oficial); null = oficial no idioma atual. */
        fun start(ctx: Context, title: String, anchor: String? = null, src: String? = null) {
            ctx.startActivity(
                Intent(ctx, ArticleActivity::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_ANCHOR, anchor)
                    .putExtra(EXTRA_SRC, src)
            )
        }

        /** Converte um link da wiki no título da página (ou null se não for página). */
        fun titleFromUri(uri: Uri?): String? {
            if (uri == null) return null
            val path = uri.path ?: return null
            val raw = if (path.startsWith("/mediawiki/index.php") || path == "/index.php") {
                uri.getQueryParameter("title")
            } else if (path.startsWith("/wiki/")) {
                path.removePrefix("/wiki/") // wikis dos mods (wiki.gg)
            } else {
                path.removePrefix("/")
            }
            if (raw.isNullOrBlank() || raw.startsWith("mediawiki/")) return null
            return raw.replace('_', ' ')
        }

        private fun hasNs(t: String, ns: List<String>) =
            ns.any { t.startsWith("$it:", ignoreCase = true) }

        // nomes dos espaços de nomes nas 12 wikis
        private val NS_CATEGORY = listOf("Category", "Categoria", "Kategorie", "Catégorie", "Categoría",
            "Kategória", "Kategori", "Категория", "カテゴリ", "분류", "分类")
        private val NS_FILE = listOf("File", "Image", "Arquivo", "Ficheiro", "Imagem", "Datei", "Bild", "Fichier",
            "Archivo", "Fájl", "Dosya", "Файл", "ファイル", "画像", "파일", "文件")
        private val NS_EXTERNAL = listOf("Special", "Especial", "Spezial", "Spécial", "Speciale", "Speciális", "Özel",
            "Служебная", "特別", "특수", "特殊", "User", "Usuário", "Utilizador", "Benutzer", "Benutzerin", "Utilisateur",
            "Usuario", "Utente", "Szerkesztő", "Kullanıcı", "Участник", "利用者", "사용자", "用户", "Template",
            "Predefinição", "Vorlage", "Modèle", "Plantilla", "Sablon", "Şablon", "Шаблон", "テンプレート", "틀", "模板",
            "Talk", "Discussão", "Diskussion", "Discussion", "Discusión", "Discussione", "Vita", "Tartışma", "Обсуждение",
            "ノート", "토론", "讨论", "MediaWiki", "Module", "Módulo", "Modul", "Модуль")
    }

    private lateinit var store: Store
    private lateinit var web: WebView
    private lateinit var progress: View
    private lateinit var errorBox: View
    private lateinit var errorText: TextView

    private lateinit var wiki: Wiki
    private lateinit var requested: String
    private var current = ""
    private var page: Page? = null
    private var triedFallback = false
    private var pendingAnchor: String? = null
    private var findSnack: Snackbar? = null
    /** Página que já passou pela tradução (evita repetir se a página terminar de carregar de novo). */
    private var translatedFor: Page? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        edgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_article)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        applyInsets(toolbar, findViewById(R.id.content))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        store = Store(this)
        WebBridge.init(this)
        web = findViewById(R.id.web)
        progress = findViewById(R.id.progress)
        errorBox = findViewById(R.id.error_box)
        errorText = findViewById(R.id.error_text)
        findViewById<View>(R.id.retry).setOnClickListener { load(force = true) }

        wiki = Wikis.of(intent.getStringExtra(EXTRA_SRC))
        requested = intent.getStringExtra(EXTRA_TITLE) ?: wiki.mainPage
        current = requested
        pendingAnchor = intent.getStringExtra(EXTRA_ANCHOR)
        supportActionBar?.title = current
        // deixa claro de onde é a página: jogo base ou mod (e qual)
        supportActionBar?.subtitle = wiki.label(this)

        setupWeb()
        // botão voltar fecha a imagem ampliada antes de sair da página
        val closeZoom = object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__closeZoom && __closeZoom()", null)
                isEnabled = false
            }
        }
        onBackPressedDispatcher.addCallback(this, closeZoom)
        Offline.attach(this, toolbar, onOnline = { if (errorBox.isVisible) load(force = false) })
        web.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun state(open: Boolean) = runOnUiThread { closeZoom.isEnabled = open }
        }, "Zoom")
        web.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun request() = runOnUiThread { page?.let { p -> if (Glossary.applies(wiki)) autoTranslate(p) } }
        }, "MT")
        load(force = false)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        web.settings.apply {
            javaScriptEnabled = true
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = store.textZoom
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                handleLink(request.url)

            override fun onPageFinished(view: WebView, url: String?) {
                pendingAnchor?.let { scrollToAnchor(it) }
                pendingAnchor = null
                page?.let { p -> if (translatedFor !== p) { translatedFor = p; translateTerms(p) } }
            }
        }
        web.setFindListener { active, count, done ->
            if (done) findSnack?.setText(if (count == 0) getString(R.string.nothing_found) else getString(R.string.find_count_fmt, active + 1, count))
        }
    }

    // ---------- Carregamento ----------

    private fun load(force: Boolean) {
        val cached = store.getPage(current, wiki.key)
        val fresh = cached != null && System.currentTimeMillis() - cached.time < WEEK
        if (!force && cached != null && fresh) {
            show(cached.page)
            return
        }
        if (!Net.online() && cached == null) {
            // já sabemos que está offline: avisa na hora em vez de deixar a tela em branco (B5)
            showError(getString(R.string.err_offline_page), null)
            return
        }
        showLoading()
        val title = current
        runAsync({ WikiApi.parse(title, wiki) }) { r ->
            r.onSuccess { p ->
                store.putPage(requested, p, wiki.key)
                show(p)
                if (force) toast(getString(R.string.page_updated))
            }.onFailure { e ->
                when {
                    e is MissingPageException && !triedFallback -> fallback()
                    cached != null -> {
                        show(cached.page)
                        toast(getString(R.string.offline_showing_saved))
                    }
                    e is MissingPageException -> showError(getString(R.string.page_not_found_fmt, title), null)
                    else -> showError(friendlyError(e, page = true), e.message ?: e.toString())
                }
            }
        }
    }

    /** Título não existe com esse nome: abre o melhor resultado da busca. */
    private fun fallback() {
        triedFallback = true
        val q = current
        runAsync({ WikiApi.search(q, wiki) }) { r ->
            val first = r.getOrNull()?.firstOrNull()
            if (first == null) {
                showError(getString(R.string.page_not_found_fmt, q), null)
            } else {
                current = first.title
                supportActionBar?.title = current
                load(force = false)
            }
        }
    }

    private fun showLoading() {
        progress.isVisible = true
        errorBox.isVisible = false
    }

    /** Mensagem curta; o detalhe técnico só aparece se a pessoa tocar em "Detalhes". */
    private fun showError(msg: String, detail: String?) {
        progress.isVisible = false
        web.isVisible = false
        errorBox.isVisible = true
        if (detail == null) {
            errorText.text = msg
            errorText.setOnClickListener(null)
            return
        }
        val more = "\n\n" + getString(R.string.show_details)
        errorText.text = msg + more
        errorText.setOnClickListener {
            errorText.text = msg + "\n\n" + getString(R.string.details_fmt, detail)
            errorText.setOnClickListener(null)
        }
    }

    private fun show(p: Page) {
        page = p
        current = p.title
        supportActionBar?.title = p.title
        progress.isVisible = false
        errorBox.isVisible = false
        web.isVisible = true
        store.addHistory(p.title, wiki.key)
        web.loadDataWithBaseURL(WikiApi.pageUrl(p.title, wiki), buildHtml(p), "text/html", "utf-8", null)
        invalidateOptionsMenu()
    }

    /** Página de mod em outro idioma: busca na wiki oficial os nomes do jogo que ainda não estão no glossário. */
    private fun translateTerms(p: Page) {
        if (!Glossary.applies(wiki)) return
        val lang = Lang.code
        val titles = Glossary.titles(p.html)
        val missing = if (Net.online()) Glossary.missing(this, lang, titles) else emptyList()
        val needTerms = Net.online() && !Glossary.hasTerms(this, lang)
        if (missing.isEmpty() && !needTerms) { offerTranslate(); return }
        runAsync({
            // termos da wiki (uma vez por idioma) e nomes do jogo citados na página; um erro não impede o outro
            if (needTerms) try { Glossary.fetchTerms(this, lang) } catch (_: Exception) {}
            if (missing.isNotEmpty()) try { Glossary.fetch(this, lang, missing) } catch (_: Exception) {}
            Glossary.knownJson(this, lang, titles)
        }) { r ->
            if (page !== p) return@runAsync // já abriu outra página
            r.getOrNull()?.let { json ->
                web.evaluateJavascript("window.__gloss&&__gloss(" + json + "," + JSONObject.quote(Lang.base()) + ");" +
                    "window.__setTerms&&__setTerms(" + Glossary.termsJson(this, lang) + ")", null)
            }
            offerTranslate() // o botão "Traduzir" aparece depois dos nomes e termos do jogo, que ficam como na wiki oficial
        }
    }

    /** Mostra na página do mod o botão "Traduzir". Nada é traduzido sem a pessoa pedir. */
    private fun offerTranslate() {
        if (AutoTranslate.target(Lang.code) == null) return
        web.evaluateJavascript("window.__mtOffer&&__mtOffer()", null)
    }

    /** Tradução automática do texto da página do mod (quando a pessoa toca em "Traduzir"), com aviso e opção de ver o original. */
    private fun autoTranslate(p: Page) {
        val lang = Lang.code
        if (AutoTranslate.target(lang) == null) return
        web.evaluateJavascript("window.__mtCollect?__mtCollect():[]") { res ->
            val texts = try {
                val a = org.json.JSONArray(res ?: "[]")
                List(a.length()) { a.optString(it) }
            } catch (_: Exception) { emptyList() }
            if (texts.isEmpty() || page !== p) return@evaluateJavascript
            runAsync({ AutoTranslate.translate(texts, lang) }) { r ->
                if (page !== p) return@runAsync
                val out = r.getOrNull()
                if (out == null) web.evaluateJavascript("window.__mtFail&&__mtFail()", null)
                else web.evaluateJavascript("window.__mtApply&&__mtApply(" + org.json.JSONArray(out) + ")", null)
            }
        }
    }

    private fun isDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun buildHtml(p: Page): String {
        val bodyClass = if (isDark()) "dark" else ""
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<style>" + Fonts.css(this) + Assets.text(this, "article.css") + "</style></head><body class=\"" + bodyClass + "\">" +
            modNotice() +
            "<h1 class=\"page-title\">" + TextUtils.htmlEncode(p.title) + "</h1>" +
            p.html + footer(p) +
            "<script>window.__t=" + jsStrings() + ";" + glossInit(p) + "</script>" +
            "<script>" + Assets.text(this, "article.js") + "</script></body></html>"
    }

    /** Nomes do jogo já conhecidos, aplicados assim que a página abre (sem esperar a internet). */
    private fun glossInit(p: Page): String {
        if (!Glossary.applies(wiki)) return ""
        val json = Glossary.knownJson(this, Lang.code, Glossary.titles(p.html))
        return "window.__glossInit={map:" + json + ",base:" + JSONObject.quote(Lang.base()) + "};" +
            "window.__terms=" + Glossary.termsJson(this, Lang.code) + ";"
    }

    /** Faixa no topo das páginas de mod: qual mod é e, fora do inglês, que a wiki do mod só existe em inglês. */
    private fun modNotice(): String {
        if (!wiki.mod) return ""
        val txt = getString(R.string.src_mod_fmt, wiki.name) +
            (if (Lang.code != "en") " · " + getString(R.string.mod_english_only) + " " + getString(R.string.mod_terms_translated) else "")
        return "<div class='mod-badge'>" + wiki.emoji + " " + TextUtils.htmlEncode(txt) + "</div>"
    }

    /** Crédito em toda página: contribuidores, licença, link para o original e para o histórico de autores. */
    private fun footer(p: Page): String {
        fun e(id: Int) = TextUtils.htmlEncode(getString(id))
        val orig = TextUtils.htmlEncode(WikiApi.pageUrl(p.title, wiki) + "?app_ext=1")
        val hist = TextUtils.htmlEncode(WikiApi.historyUrl(p.title, wiki))
        val credit = if (wiki.mod) {
            TextUtils.htmlEncode(getString(R.string.article_footer_mod_fmt, wiki.name + " Wiki", wiki.license)) +
                "</p><p>" + e(R.string.article_footer_mod_art)
        } else {
            e(R.string.article_footer) + "</p><p>" + e(R.string.article_footer_art)
        }
        return "<div class='credit'><p>" + credit +
            "</p><p><a class='ext' href='" + orig + "'>" + e(R.string.view_original) + " ›</a> · " +
            "<a class='ext' href='" + hist + "'>" + e(R.string.page_authors) + " ›</a> · " +
            "<a class='ext' href='" + wiki.licenseUrl + "'>" + wiki.license + " ›</a></p></div>"
    }

    private fun jsStrings(): String = JSONObject()
        .put("more", getString(R.string.js_more_details))
        .put("showAll", getString(R.string.js_show_all))
        .put("filter", getString(R.string.js_filter))
        .put("onPage", getString(R.string.js_on_this_page))
        .put("readIntro", getString(R.string.js_read_intro))
        .put("seeAlso", getString(R.string.js_see_also))
        .put("showTable", getString(R.string.js_show_table))
        .put("show", getString(R.string.js_show))
        .put("zoomHint", getString(R.string.js_zoom_hint))
        .put("close", getString(R.string.close))
        .put("mtWorking", getString(R.string.mt_working))
        .put("mtNotice", getString(R.string.mt_notice))
        .put("mtOriginalShown", getString(R.string.mt_original_shown))
        .put("mtSeeOriginal", getString(R.string.mt_see_original))
        .put("mtSeeTranslation", getString(R.string.mt_see_translation))
        .toString()

    // ---------- Links ----------

    private fun handleLink(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return true
        if (scheme != "http" && scheme != "https") return true
        val host = uri.host?.removePrefix("www.")
        if (uri.getQueryParameter("app_ext") != null) {
            openExternal(Uri.parse(uri.toString().replace("?app_ext=1", ""))); return true
        }
        if (uri.getQueryParameter("action") == "history") {
            openExternal(uri); return true
        }
        if (host != wiki.host) {
            // link para outra wiki conhecida (ex.: página de mod que cita a wiki oficial): abre aqui mesmo
            val other = Wikis.byHost(host)
            val t = if (other != null && uri.getQueryParameter("redlink") == null) titleFromUri(uri) else null
            if (other != null && t != null && !hasNs(t, NS_CATEGORY) && !hasNs(t, NS_FILE) && !hasNs(t, NS_EXTERNAL)) {
                start(this, t, uri.fragment, other.key)
            } else openExternal(uri)
            return true
        }
        if (uri.getQueryParameter("redlink") != null) {
            toast(getString(R.string.page_missing_on_wiki)); return true
        }
        val action = uri.getQueryParameter("action")
        if (action == "edit" || action == "submit" || uri.getQueryParameter("veaction") != null) {
            toast(getString(R.string.read_only)); return true // o app nunca edita a wiki
        }
        val t = titleFromUri(uri)
        val frag = uri.fragment
        if (t == null || t.equals(current, ignoreCase = true)) {
            if (frag != null) scrollToAnchor(frag)
            return true
        }
        when {
            hasNs(t, NS_CATEGORY) -> ListActivity.start(this, ListActivity.MODE_CATEGORY, t, wiki.key)
            hasNs(t, NS_FILE) -> { /* imagem: ignora */ }
            hasNs(t, NS_EXTERNAL) -> openExternal(uri)
            else -> start(this, t, frag, wiki.key)
        }
        return true
    }

    private fun scrollToAnchor(anchor: String) {
        val js = "window.__goto && window.__goto(" + JSONObject.quote(anchor) + ")"
        web.evaluateJavascript(js, null)
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.no_browser))
        }
    }

    // ---------- Menu ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.article_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val loaded = page != null
        menu.findItem(R.id.action_fav)?.apply {
            isEnabled = loaded
            val fav = loaded && store.isFavorite(current, wiki.key)
            setIcon(if (fav) R.drawable.ic_star else R.drawable.ic_star_border)
            title = getString(if (fav) R.string.fav_remove else R.string.fav_add)
        }
        menu.findItem(R.id.action_sections)?.isEnabled = !page?.sections.isNullOrEmpty()
        return super.onPrepareOptionsMenu(menu)
    }

    /** Seta de voltar no topo: volta para a tela anterior, como o botão do aparelho. */
    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun goHome() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val p = page
        when (item.itemId) {
            R.id.action_fav -> if (p != null) {
                val now = store.toggleFavorite(p.title, wiki.key)
                toast(getString(if (now) R.string.fav_added else R.string.fav_removed))
                invalidateOptionsMenu()
            }
            R.id.action_home -> goHome()
            R.id.action_sections -> showSections()
            R.id.action_find -> askFind()
            R.id.action_refresh -> load(force = true)
            R.id.action_text -> chooseTextSize()
            R.id.action_share -> if (p != null) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, p.title + " — " + WikiApi.pageUrl(p.title, wiki))
                startActivity(Intent.createChooser(send, getString(R.string.share)))
            }
            R.id.action_browser -> openExternal(Uri.parse(WikiApi.pageUrl(current, wiki)))
            R.id.action_authors -> openExternal(Uri.parse(WikiApi.historyUrl(current, wiki)))
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun showSections() {
        val secs = page?.sections.orEmpty()
        if (secs.isEmpty()) return
        val labels = secs.map { "    ".repeat((it.level - 1).coerceAtLeast(0)) + it.line }.toTypedArray()
        wikiDialog()
            .setTitle(R.string.sections)
            .setItems(labels) { _, i -> scrollToAnchor(secs[i].anchor) }
            .show().framed()
    }

    private fun askFind() {
        val input = EditText(this).apply {
            hint = getString(R.string.find_hint)
            isSingleLine = true
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        wikiDialog()
            .setTitle(R.string.find_in_page)
            .setView(box)
            .setPositiveButton(R.string.find_go) { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) {
                    web.findAllAsync(q)
                    showFindSnack(getString(R.string.searching))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        input.requestFocus()
    }

    private fun showFindSnack(text: String) {
        val s = Snackbar.make(web, text, Snackbar.LENGTH_INDEFINITE)
            .setAction(getString(R.string.next)) {
                web.findNext(true)
                showFindSnack("…")
            }
        findSnack = s
        s.show()
        // some sozinho se a pessoa não tocar em "Próximo" (B8)
        handler.removeCallbacks(hideFind)
        handler.postDelayed(hideFind, 7000)
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideFind = Runnable {
        findSnack?.dismiss()
        findSnack = null
    }

    private fun chooseTextSize() {
        val values = intArrayOf(85, 100, 115, 135)
        val labels = arrayOf(getString(R.string.size_small), getString(R.string.size_normal),
            getString(R.string.size_large), getString(R.string.size_xlarge))
        val cur = values.indexOf(store.textZoom).coerceAtLeast(0)
        wikiDialog()
            .setTitle(R.string.text_size)
            .setSingleChoiceItems(labels, cur) { d, i ->
                store.textZoom = values[i]
                web.settings.textZoom = values[i]
                d.dismiss()
            }
            .show().framed()
    }

    override fun onDestroy() {
        handler.removeCallbacks(hideFind)
        (web.parent as? android.view.ViewGroup)?.removeView(web) // tira da tela antes de destruir
        web.destroy()
        super.onDestroy()
    }
}
