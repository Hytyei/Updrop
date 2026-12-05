package app.updrop.data

/** One card from Farsroid's own search page. */
data class SearchHit(
    val url: String,
    val name: String,       // English app name
    val faName: String,     // Persian subtitle
    val iconUrl: String?,
    val rating: String?,    // "4.7", or null when unrated
)

/**
 * Parses https://www.farsroid.com/?s=QUERY (page N: /page/N/?s=QUERY).
 * Each result is an `<article class="post-item …">` with a link, `entry-title` (English),
 * `fa-title`, a thumbnail and a star rating. Windows programs show up too; they have no APKs.
 */
object SearchParser {
    private val article = Regex("""<article class="post-item[^"]*">(.*?)</article>""", RegexOption.DOT_MATCHES_ALL)
    private val href = Regex("""href="(https://www\.farsroid\.com/[^"]+)"""")
    private val title = Regex("""class="entry-title">([^<]*)""")
    private val faTitle = Regex("""class="fa-title">([^<]*)""")
    private val icon = Regex("""(?:data-src|src)="(https://[^"]+/wp-content/uploads/[^"]+)"""")
    private val rating = Regex("""average-rating">\s*([0-9.]+)""")

    fun parse(html: String): List<SearchHit> {
        // results sit in the "ma_post_grid" block; without it there is nothing to list
        val start = html.indexOf("class=\"ma_post_grid\"")
        if (start < 0) return emptyList()
        return article.findAll(html.substring(start)).mapNotNull { m ->
            val x = m.groupValues[1]
            val url = href.find(x)?.groupValues?.get(1) ?: return@mapNotNull null
            val name = title.find(x)?.groupValues?.get(1)?.let(FarsroidParser::decodeEntities)?.trim().orEmpty()
            if (name.isBlank() || isWindows(url)) return@mapNotNull null
            SearchHit(
                url = url, name = name,
                faName = faTitle.find(x)?.groupValues?.get(1)?.let(FarsroidParser::decodeEntities)?.trim().orEmpty(),
                iconUrl = icon.find(x)?.groupValues?.get(1),
                rating = rating.find(x)?.groupValues?.get(1)?.takeIf { it.toFloatOrNull()?.let { r -> r > 0f } == true },
            )
        }.distinctBy { it.url }.toList()
    }

    private fun isWindows(url: String) = url.trimEnd('/').substringAfterLast('/').let { it.endsWith("-windows") || it.endsWith("-for-windows") }
}
