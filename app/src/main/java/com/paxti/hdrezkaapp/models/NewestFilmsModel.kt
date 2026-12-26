package com.paxti.hdrezkaapp.models

import android.util.Log;
import android.util.ArrayMap
import android.webkit.CookieManager
import com.paxti.hdrezkaapp.objects.Film
import com.paxti.hdrezkaapp.objects.SeriesUpdateItem
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.utils.Telemetry
import org.jsoup.HttpStatusException
import org.jsoup.nodes.Document

object NewestFilmsModel {
    private const val NEW = "/engine/ajax/get_newest_slider_content.php"
    val SORTS: ArrayList<String> = arrayListOf("newest_slider_content", "last", "popular", "soon", "watching", "new")
    val TYPES: ArrayList<String> = arrayListOf("0", "1", "2", "3", "82") // all, films, serials, multfilms, anime

    fun getNewestFilms(page: Int, sort: String, type: String): ArrayList<Film> {

        var link = SettingsData.provider + "/page/$page/?filter=$sort"
        if (page == 1) link = SettingsData.provider + "/?filter=$sort"

        // fixed site bug
        if (type != "0") {
            link += "&genre=$type"
        }

        return Telemetry.trace("film_list", "source" to "filter") { span ->
            val doc: Document = BaseModel.getJsoup(link).get()
            FilmsListModel.getFilmsFromPage(doc).also { span.metric("items", it.size.toLong()) }
        }
    }

    fun getNewFilms(type: String): ArrayList<Film> {
        val data: ArrayMap<String, String> = ArrayMap()
        data["id"] = type

        return Telemetry.trace("film_list", "source" to "slider") { span ->
            val result: Document? = BaseModel.getJsoup(SettingsData.provider + NEW).data(data).post()
            if (result != null) {
                FilmsListModel.getFilmsFromPage(result).also { span.metric("items", it.size.toLong()) }
            } else {
                throw HttpStatusException("failed to get new films", 404, SettingsData.provider)
            }
        }
    }

    fun getFreshFilms(page: Int, type: String): ArrayList<Film> {
        var link = SettingsData.provider + "/new/page/$page/?filter=last"

        if (type != "0") {
            link += "&genre=$type"
        }

        val doc: Document = BaseModel.getJsoup(link).get()
        Log.d("FRESH_FILMS" , link);
        return FilmsListModel.getFilmsFromPage(doc)
    }

    fun getSeriesUpdates(): LinkedHashMap<String, ArrayList<SeriesUpdateItem>> {
        val doc: Document = BaseModel.getJsoup(SettingsData.provider)
            .header("Cookie", CookieManager.getInstance().getCookie(SettingsData.provider))
            .get()

        val seriesUpdates: LinkedHashMap<String, ArrayList<SeriesUpdateItem>> = LinkedHashMap()

        val blocks = doc.select("div.b-seriesupdate__block")
        if (blocks.size > 0) {
            for (block in blocks) {
                var date = ""
                val dateItem = block.select("div.b-seriesupdate__block_date")
                if (dateItem != null) {
                    date = dateItem.text().replace(" развернуть", "")
                }

                val series: ArrayList<SeriesUpdateItem> = ArrayList()
                val seriesItems = block.select("li.b-seriesupdate__block_list_item")
                for (item in seriesItems) {
                    val title = item.select("div.cell a.b-seriesupdate__block_list_link").text()
                    val link = item.select("div.cell a.b-seriesupdate__block_list_link").attr("href")
                    val season = item.select("span.season").text()
                    val episodeItems = item.select("span.cell")
                    var episode = ""
                    if (episodeItems.size > 0) {
                        episode = episodeItems[0].ownText()
                    }
                    val voice = item.select("span.cell i").text()
                    val isUserWatch = item.hasClass("tracked")

                    if (link.isNotEmpty() && title.isNotEmpty()) {
                        series.add(SeriesUpdateItem(link, title, season, episode, voice, isUserWatch))
                    }
                }

                seriesUpdates[date] = series
            }
        }

        return seriesUpdates
    }
}