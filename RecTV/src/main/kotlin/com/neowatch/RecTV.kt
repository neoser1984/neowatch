package com.neowatch

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * RecTV
 *
 * - API adresi uygulamanın Firebase Remote Config'inden ("api_url") okunur; okunamazsa [mainUrl] kullanılır.
 * - Bölüm (season) ve arama uçları HMAC imzası ister:
 *   X-HMAC = HMAC-SHA256(anahtar, "METOT\nYOL\nZAMAN\nNONCE\nsha256(gövde)")
 * - Kaynaklarda düz "url" yoksa "enc_url" AES-256-GCM ile çözülür.
 */
class RecTV : MainAPI() {
    override var mainUrl              = "https://a.psrectv80.xyz"
    override var name                 = "RecTV"
    override val hasMainPage          = true
    override var lang                 = "tr"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.Movie, TvType.Live, TvType.TvSeries)

    companion object {
        private const val SW_KEY      = "4F5A9C3D9A86FA54EACEDDD635185/c3c5bd17-e37b-4b94-a944-8a3688a30452"
        private const val HMAC_KEY    = "3508611138826751fdf77beaa6f93eb93fd27e6a5acb910e7aad22665513dd6e"
        private const val AES_KEY_HEX = "666482389dc76bfa57068407418f7dac9f6c14b6868856b169165b9fac7d812e"
        private const val APP_VERSION = "157"
        private const val CLIENT_ID   = "rectv-android"
        private const val API_UA      = "googleusercontent"
        private const val REFERER     = "https://twitter.com/"

        private const val FIREBASE_URL     = "https://firebaseremoteconfig.googleapis.com/v1/projects/791583031279/namespaces/firebase:fetch"
        private const val FIREBASE_KEY     = "AIzaSyBbhpzG8Ecohu9yArfCO5tF13BQLhjLahc"
        private const val FIREBASE_PACKAGE = "com.rectv.shot"

        // 30 Kasım 2026: üçü de aynı API'yi veriyor (fastly_api sertifika hatası verdiği için yok)
        private val YEDEK_ADRESLER = listOf("https://a.psrectv80.xyz", "https://a.prectv70.lol", "https://m.prectv72.lol")
    }

    // ? API adresleri: Firebase (api_url, rectv_api_url_enc, rectv_domains_enc) + yedekler.
    // ? Bir adres zaman aşımına uğrar ya da JSON dışı yanıt verirse sıradaki denenir; çalışan adres hatırlanır.
    @Volatile private var adaylar: List<String>? = null
    @Volatile private var calisan: String? = null
    private val adayKilidi = Mutex()

    override val mainPage = mainPageOf(
        "/api/channel/by/filtres/0/0/SAYFA/"      to "Canlı",
        "/api/movie/by/filtres/0/created/SAYFA/"  to "Son Filmler",
        "/api/serie/by/filtres/0/created/SAYFA/"  to "Son Diziler",
        "/api/movie/by/filtres/14/created/SAYFA/" to "Aile",
        "/api/movie/by/filtres/1/created/SAYFA/"  to "Aksiyon",
        "/api/movie/by/filtres/13/created/SAYFA/" to "Animasyon",
        "/api/movie/by/filtres/19/created/SAYFA/" to "Belgesel",
        "/api/movie/by/filtres/4/created/SAYFA/"  to "Bilim Kurgu",
        "/api/movie/by/filtres/2/created/SAYFA/"  to "Dram",
        "/api/movie/by/filtres/10/created/SAYFA/" to "Fantastik",
        "/api/movie/by/filtres/3/created/SAYFA/"  to "Komedi",
        "/api/movie/by/filtres/8/created/SAYFA/"  to "Korku",
        "/api/movie/by/filtres/17/created/SAYFA/" to "Macera",
        "/api/movie/by/filtres/5/created/SAYFA/"  to "Romantik"
    )

    private suspend fun apiAdaylari(): List<String> {
        adaylar?.let { return it }
        return adayKilidi.withLock {
            adaylar?.let { return@withLock it }
            val liste = mutableListOf<String>()
            runCatching {
                val govde = JSONObject()
                    .put("appBuild", "81")
                    .put("appInstanceId", "evON8ZdeSr-0wUYxf0qs68")
                    .put("appId", "1:791583031279:android:1")
                    .toString()

                val yanit = app.post(
                    FIREBASE_URL,
                    headers     = mapOf(
                        "X-Goog-Api-Key"    to FIREBASE_KEY,
                        "X-Android-Package" to FIREBASE_PACKAGE,
                        "User-Agent"        to "Dalvik/2.1.0 (Linux; U; Android 12)"
                    ),
                    requestBody = govde.toRequestBody("application/json; charset=utf-8".toMediaType()),
                    timeout     = 15L
                ).text

                val g = JSONObject(yanit).optJSONObject("entries") ?: return@runCatching
                for (anahtar in listOf("api_url", "api_url_son", "api_url_1")) tabanYap(g.optString(anahtar))?.let { liste.add(it) }
                g.dize("rectv_api_url_enc")?.let { encCoz(it) }?.let { tabanYap(it) }?.let { liste.add(it) }
                g.dize("rectv_domains_enc")?.let { encCoz(it) }?.let { runCatching { JSONArray(it) }.getOrNull() }?.let { dizi ->
                    for (i in 0 until dizi.length()) tabanYap(dizi.optString(i))?.let { liste.add(it) }
                }
            }.onFailure { Log.w("RCTV", "Firebase okunamadı » ${it.message}") }

            liste.addAll(YEDEK_ADRESLER)
            val sonuc = liste.distinct()
            Log.d("RCTV", "API adayları » ${sonuc.joinToString()}")
            adaylar = sonuc
            sonuc
        }
    }

    private fun tabanYap(ham: String?): String? {
        val s = ham?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        val u = (if (s.startsWith("http")) s else "https://$s").trimEnd('/').removeSuffix("/api").trimEnd('/')
        return u.takeIf { Regex("""^https?://[^/\s]+$""").matches(it) }
    }

    // ? İmzalı istek başlıkları
    private fun imzaliBasliklar(metot: String, yol: String, govde: String = ""): Map<String, String> {
        val zaman = (System.currentTimeMillis() / 1000L).toString()
        val nonce = UUID.randomUUID().toString()
        val imza  = hmacHex("$metot\n$yol\n$zaman\n$nonce\n${sha256Hex(govde)}")

        return mapOf(
            "User-Agent"    to API_UA,
            "Referer"       to REFERER,
            "Accept"        to "application/json",
            "X-Timestamp"   to zaman,
            "X-Nonce"       to nonce,
            "X-HMAC"        to imza,
            "X-Signature"   to imza,
            "X-App-Version" to APP_VERSION,
            "X-Client-Id"   to CLIENT_ID
        )
    }

    private suspend fun apiGet(yol: String): String {
        val liste = apiAdaylari()
        val oncelikli = calisan
        val sira = listOfNotNull(oncelikli) + liste.filter { it != oncelikli }
        var sonHata: Throwable? = null

        for (taban in sira.take(5)) {
            val sonuc = runCatching { app.get("$taban$yol", headers = imzaliBasliklar("GET", yol), timeout = 15L) }
            val yanit = sonuc.getOrNull()
            val metin = runCatching { yanit?.text }.getOrNull()
            val bas   = metin?.trimStart()?.firstOrNull()
            if (yanit != null && yanit.isSuccessful && (bas == '[' || bas == '{')) {
                if (calisan != taban) {
                    Log.d("RCTV", "API adresi » $taban")
                    calisan = taban
                    mainUrl = taban
                }
                return metin
            }
            sonHata = sonuc.exceptionOrNull()
            Log.w("RCTV", "API » $taban » ${yanit?.code ?: sonHata?.javaClass?.simpleName} » ${sonHata?.message ?: metin?.take(80)} » $yol")
        }

        throw ErrorLoadingException("RecTV sunucusu yanıt vermedi (${sonHata?.javaClass?.simpleName ?: "geçersiz yanıt"}). Biraz sonra tekrar deneyin.")
    }

    // ! API'den gelen kayıt olduğu gibi (ham JSON) veri olarak taşınır; Jackson ile yeniden yazılmaz.
    // ! Kasım 2026: TV'de bağlantı çıkmaması üzerine okuma org.json'a alındı ve ayrıntılı kayıt eklendi.
    private fun aramaSonucu(o: JSONObject, canli: Boolean = false): SearchResponse {
        val item   = kayitOku(o)
        val veri   = o.toString()
        val baslik = if (kilitliMi(o)) "${item.title} (kilitli)" else item.title
        return when {
            canli || canliMi(item) -> newLiveSearchResponse(baslik, veri, TvType.Live) { this.posterUrl = item.image }
            item.type == "serie"   -> newTvSeriesSearchResponse(baslik, veri, TvType.TvSeries) { this.posterUrl = item.image }
            else                   -> newMovieSearchResponse(baslik, veri, TvType.Movie) { this.posterUrl = item.image }
        }
    }

    // ? Kasım 2026: beIN Sports, S Sport Plus, Tabii Spor gibi kanalların kaynakları "locked": true, "reason": "AD_UNLOCK_REQUIRED"
    // ? olarak ve adres olmadan geliyor; uygulama bunları reklam izleterek ya da premium üyelikle açıyor. Eklenti bu kilidi aşmaz.
    private fun kilitliMi(o: JSONObject): Boolean {
        val kaynaklar = nesneler(o.optJSONArray("sources"))
        return kaynaklar.isNotEmpty() && kaynaklar.all { k ->
            k.optBoolean("locked", false) || (k.dize("url") == null && k.dize("enc_url") == null)
        }
    }

    private val KILIT_NOTU = "🔒 Bu yayın RecTV uygulamasında yalnızca reklam izleyerek ya da premium üyelikle açılıyor. " +
        "Sunucu yayın adresini vermediği için eklentide oynatılamaz."

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val yol   = request.data.replace("SAYFA", "${page - 1}") + "$SW_KEY/"
        val ham   = apiGet(yol)
        val dizi  = runCatching { JSONArray(ham) }
            .onFailure { Log.w("RCTV", "liste okunamadı » $yol » ${it.message} » ${ham.take(120)}") }.getOrNull()
        val icerik = nesneler(dizi).map { aramaSonucu(it) }

        return newHomePageResponse(request.name, icerik, hasNext = icerik.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val kodlu  = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val ham    = apiGet("/api/search/$kodlu/$SW_KEY/")
        if (ham.trimStart().startsWith("[")) return nesneler(runCatching { JSONArray(ham) }.getOrNull()).map { aramaSonucu(it) }
        val nesne  = runCatching { JSONObject(ham) }
            .onFailure { Log.w("RCTV", "arama okunamadı » ${it.message} » ${ham.take(120)}") }.getOrNull() ?: return emptyList()

        return nesneler(nesne.optJSONArray("channels")).map { aramaSonucu(it, canli = true) } +
               nesneler(nesne.optJSONArray("posters")).map { aramaSonucu(it) }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val nesne = runCatching { JSONObject(url) }
            .onFailure { Log.w("RCTV", "ayrıntı okunamadı » ${it.message} » ${url.take(120)}") }.getOrNull() ?: return null
        val veri  = kayitOku(nesne)

        if (veri.type == "serie") {
            val ham      = apiGet("/api/season/by/serie/${veri.id}/$SW_KEY/")
            val sezonlar = runCatching { JSONArray(ham) }
                .onFailure { Log.w("RCTV", "sezonlar okunamadı » ${veri.id} » ${it.message} » ${ham.take(120)}") }.getOrNull() ?: return null

            val episodes    = mutableMapOf<DubStatus, MutableList<Episode>>()
            val numberRegex = Regex("\\d+")
            var kaynaksiz   = 0

            for (sezon in nesneler(sezonlar)) {
                val sezonAdi = sezon.dize("title").orEmpty()
                val dublaj = when {
                    sezonAdi.contains("altyazı", ignoreCase = true) -> DubStatus.Subbed
                    sezonAdi.contains("dublaj", ignoreCase = true)  -> DubStatus.Dubbed
                    else                                            -> DubStatus.None
                }

                for (bolum in nesneler(sezon.optJSONArray("episodes"))) {
                    val bolumAdi = bolum.dize("title").orEmpty()
                    val kaynak   = kaynaklariOku(bolum.optJSONArray("sources")).firstNotNullOfOrNull { kaynakAdresi(it) }
                    if (kaynak == null) { kaynaksiz++; continue }

                    episodes.getOrPut(dublaj) { mutableListOf() }.add(newEpisode(kaynak) {
                        this.name        = bolumAdi
                        this.season      = numberRegex.find(sezonAdi)?.value?.toIntOrNull()
                        this.episode     = numberRegex.find(bolumAdi)?.value?.toIntOrNull()
                        this.description = sezonAdi.substringAfter(".S ")
                        this.posterUrl   = veri.image
                    })
                }
            }
            Log.d("RCTV", "dizi ${veri.id} » ${episodes.values.sumOf { it.size }} bölüm, kaynaksız $kaynaksiz")

            return newAnimeLoadResponse(name = veri.title, url = url, type = TvType.TvSeries, comingSoonIfNone = false) {
                this.episodes  = episodes.mapValues { it.value.toList() }.toMutableMap()
                this.posterUrl = veri.image
                this.plot      = veri.description
                this.year      = veri.year
                this.tags      = veri.genres?.map { it.title }
                this.score     = Score.from10("${veri.rating}")
            }
        }

        val aciklama = if (kilitliMi(nesne)) listOfNotNull(KILIT_NOTU, veri.description).joinToString("\n\n") else veri.description

        return if (!canliMi(veri)) {
            newMovieLoadResponse(veri.title, url, TvType.Movie, url) {
                this.posterUrl = veri.image
                this.plot      = aciklama
                this.year      = veri.year
                this.tags      = veri.genres?.map { it.title }
                this.score     = Score.from10("${veri.rating}")
            }
        } else {
            newLiveStreamLoadResponse(veri.title, url, url) {
                this.posterUrl = veri.image
                this.plot      = aciklama
                this.tags      = veri.genres?.map { it.title }
            }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        if (data.startsWith("http")) {
            Log.d("RCTV", "data » $data")
            callback.invoke(baglanti(this.name, data, null))
            return true
        }

        val nesne = runCatching { JSONObject(data) }
            .onFailure { Log.w("RCTV", "veri okunamadı » ${it.message} » uzunluk=${data.length} » ${data.take(120)}") }.getOrNull() ?: return false
        val kaynaklar = kaynaklariOku(nesne.optJSONArray("sources"))
        Log.d("RCTV", "veri id=${nesne.opt("id")} '${nesne.dize("title")}' kaynak=${kaynaklar.size}")
        nesneler(nesne.optJSONArray("sources")).filter { it.optBoolean("locked", false) }.forEach {
            Log.d("RCTV", "kaynak kilitli » ${it.dize("title")} » ${it.dize("reason")} (uygulamada reklam/premium ile açılıyor)")
        }

        var bulundu = false
        for (source in kaynaklar) {
            val adres = kaynakAdresi(source)
            Log.d("RCTV", "source » ${source.type} » url=${if (source.url.isNullOrBlank()) "yok" else "var"} enc=${if (source.encUrl.isNullOrBlank()) "yok" else "var"} » ${adres ?: "ÇÖZÜLEMEDİ"}")
            if (adres == null) continue
            callback.invoke(baglanti("${this.name} - ${source.title ?: source.type ?: "Kaynak"}", adres, source.type))
            bulundu = true
        }

        return bulundu
    }

    // ? org.json yardımcıları (Android'in org.json'ı JSON null için optString'de "null" döndürür)
    private fun JSONObject.dize(ad: String): String? = optString(ad, "").takeIf { it.isNotBlank() && it != "null" }

    private fun nesneler(dizi: JSONArray?): List<JSONObject> =
        if (dizi == null) emptyList() else (0 until dizi.length()).mapNotNull { dizi.optJSONObject(it) }

    private fun canliMi(item: RecItem): Boolean = item.label == "CANLI" || item.label == "Canlı"

    private fun kaynaklariOku(dizi: JSONArray?): List<Source> = nesneler(dizi).map { k ->
        Source(id = k.optInt("id"), title = k.dize("title"), type = k.dize("type"), url = k.dize("url"), encUrl = k.dize("enc_url"))
    }

    private fun kayitOku(o: JSONObject): RecItem = RecItem(
        id          = o.optInt("id"),
        type        = o.dize("type"),
        title       = o.dize("title") ?: o.dize("name").orEmpty(),
        label       = o.dize("label"),
        sublabel    = o.dize("sublabel"),
        description = o.dize("description"),
        year        = o.optInt("year", 0).takeIf { it > 0 },
        imdb        = o.optDouble("imdb").takeIf { !it.isNaN() },
        rating      = o.optDouble("rating").takeIf { !it.isNaN() }?.toFloat(),
        duration    = o.dize("duration"),
        image       = o.dize("image"),
        genres      = nesneler(o.optJSONArray("genres")).map { Genre(it.optInt("id"), it.dize("title").orEmpty()) },
        sources     = kaynaklariOku(o.optJSONArray("sources"))
    )

    private suspend fun baglanti(isim: String, adres: String, tur: String?): ExtractorLink {
        val linkTuru = when {
            tur == "mp4" || adres.substringBefore("?").endsWith(".mp4") && !adres.contains(".m3u8") -> ExtractorLinkType.VIDEO
            else                                                                                       -> ExtractorLinkType.M3U8
        }

        return newExtractorLink(source = this.name, name = isim, url = adres, type = linkTuru) {
            this.referer = REFERER
            this.quality = Qualities.Unknown.value
            this.headers = mapOf("User-Agent" to API_UA, "Referer" to REFERER)
        }
    }

    private fun kaynakAdresi(source: Source): String? {
        source.url?.takeIf { it.startsWith("http") }?.let { return it }
        return source.encUrl?.let { encCoz(it) }?.takeIf { it.startsWith("http") }
    }

    // ? enc_url: base64( iv[12] + şifreli + etiket[16] ), AES-256-GCM
    private fun encCoz(sifreli: String): String? = runCatching {
        val ham    = base64DecodeArray(sifreli)
        if (ham.size < 28) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(hexToBytes(AES_KEY_HEX), "AES"), GCMParameterSpec(128, ham.copyOfRange(0, 12)))
        String(cipher.doFinal(ham.copyOfRange(12, ham.size)), Charsets.UTF_8)
    }.getOrNull()

    private fun sha256Hex(metin: String): String =
        MessageDigest.getInstance("SHA-256").digest(metin.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun hmacHex(mesaj: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(HMAC_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(mesaj.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return Interceptor { chain ->
            val istek = chain.request().newBuilder()
                .removeHeader("If-None-Match")
                .header("User-Agent", API_UA)
                .header("Referer", REFERER)
                .build()
            chain.proceed(istek)
        }
    }
}
