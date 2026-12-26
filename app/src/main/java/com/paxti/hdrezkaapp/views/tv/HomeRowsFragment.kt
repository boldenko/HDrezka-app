package com.paxti.hdrezkaapp.views.tv

import android.content.Context
import android.os.Bundle
import android.view.View
import androidx.core.content.ContextCompat
import androidx.leanback.app.RowsSupportFragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.Row
import androidx.leanback.widget.RowPresenter
import com.paxti.hdrezkaapp.R
import com.paxti.hdrezkaapp.interfaces.IConnection
import com.paxti.hdrezkaapp.interfaces.OnFragmentInteractionListener
import com.paxti.hdrezkaapp.models.AppDatabase
import com.paxti.hdrezkaapp.models.NewestFilmsModel
import com.paxti.hdrezkaapp.objects.Film
import com.paxti.hdrezkaapp.utils.ExceptionHelper
import com.paxti.hdrezkaapp.utils.FragmentOpener
import com.paxti.hdrezkaapp.utils.Telemetry
import com.paxti.hdrezkaapp.utils.UrlUtils
import com.paxti.hdrezkaapp.constants.FilmType
import com.paxti.hdrezkaapp.views.tv.ember.EmberBackdropPresenter
import com.paxti.hdrezkaapp.views.tv.ember.EmberHeaderPresenter
import com.paxti.hdrezkaapp.views.tv.ember.EmberListRowPresenter
import com.paxti.hdrezkaapp.views.tv.ember.EmberPosterPresenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeRowsFragment : RowsSupportFragment(), OnItemViewClickedListener, IConnection {

    companion object {
        private const val MAX_ITEMS_PER_ROW = 20
        private const val ROW_NEW = 0
        private const val ROW_HISTORY = 1
        private const val ROW_BOOKMARKS = 2
    }

    private lateinit var fragmentListener: OnFragmentInteractionListener
    private lateinit var rowsAdapter: ArrayObjectAdapter
    private lateinit var newestRowAdapter: ArrayObjectAdapter
    private lateinit var historyRowAdapter: ArrayObjectAdapter
    private lateinit var bookmarksRowAdapter: ArrayObjectAdapter

    override fun onAttach(context: Context) {
        super.onAttach(context)
        fragmentListener = context as OnFragmentInteractionListener
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupRows()
        onItemViewClickedListener = this
        loadData()
    }

    // FragmentOpener navigates via NEXT_FRAGMENT_HIDE, so returning here shows this (hidden)
    // fragment without recreating it. Reload the local-DB rows so a bookmark/watch added on a
    // detail screen appears immediately instead of only after switching tabs.
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && ::historyRowAdapter.isInitialized) {
            loadHistory()
            loadBookmarks()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.setBackgroundColor(ContextCompat.getColor(view.context, R.color.ember_ink_900))
        // RowsSupportFragment's Widget.Leanback.Rows.VerticalGridView style has no
        // paddingStart (unlike VerticalGridSupportFragment which gets 56dp via
        // ?attr/browsePaddingStart). Our 180dp Ember cards make 56dp feel excessive,
        // so apply a tighter leading offset just for breathing room from the drawer.
        val leadingPx = (24 * view.resources.displayMetrics.density).toInt()
        view.setPadding(leadingPx, view.paddingTop, view.paddingRight, view.paddingBottom)
    }

    private fun setupRows() {
        val listRowPresenter = EmberListRowPresenter().apply {
            headerPresenter = EmberHeaderPresenter()
        }
        rowsAdapter = ArrayObjectAdapter(listRowPresenter)

        newestRowAdapter = ArrayObjectAdapter(EmberPosterPresenter())
        // Uniform 16:9 landscape cards: TMDB backdrop for both movies and series so the whole
        // "continue watching" row is visually consistent (TMDB has backdrops for movies too).
        historyRowAdapter = ArrayObjectAdapter(EmberBackdropPresenter())
        bookmarksRowAdapter = ArrayObjectAdapter(EmberPosterPresenter())

        rowsAdapter.add(ListRow(HeaderItem(ROW_NEW.toLong(), getString(R.string.home_row_new)), newestRowAdapter))
        rowsAdapter.add(ListRow(HeaderItem(ROW_HISTORY.toLong(), getString(R.string.home_row_history)), historyRowAdapter))
        rowsAdapter.add(ListRow(HeaderItem(ROW_BOOKMARKS.toLong(), getString(R.string.home_row_bookmarks)), bookmarksRowAdapter))

        adapter = rowsAdapter
    }

    private fun loadData() {
        loadNewest()
        loadHistory()
        loadBookmarks()
    }

    private fun loadNewest() {
        // From request to the row being filled on screen (fetch + parse + main-thread hand-off).
        val span = Telemetry.startTrace("tv_home_load")
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val films = NewestFilmsModel.getNewFilms("0")
                // getFilmsFromPage() leaves filmId null and stores the site's raw
                // absolute data-url (canonical domain), which breaks getMainDataByLink
                // when that domain is blocked. Normalize to the current provider and
                // populate filmId so lookups use the domain-independent id path.
                for (film in films) {
                    film.filmLink?.let { link ->
                        if (film.filmId == null) film.filmId = UrlUtils.extractFilmIdFromUrl(link)
                        film.filmLink = UrlUtils.buildFullUrl(link)
                    }
                }
                val capped = if (films.size > MAX_ITEMS_PER_ROW) ArrayList(films.subList(0, MAX_ITEMS_PER_ROW)) else films
                withContext(Dispatchers.Main) {
                    if (isAdded) newestRowAdapter.addAll(0, capped)
                    span.metric("items", capped.size.toLong())
                    span.stop(if (isAdded) "ok" else "abandoned")
                }
            } catch (e: Exception) {
                span.stop("error")
                ExceptionHelper.catchException(e, this@HomeRowsFragment)
            }
        }
    }

    private fun loadHistory() {
        val ctx = context ?: return
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val rows = AppDatabase.getDatabase(ctx).watchLaterDAO()?.getAll().orEmpty()
                val films = rows.take(MAX_ITEMS_PER_ROW).map { entity ->
                    Film(entity.id.toIntOrNull() ?: 0).apply {
                        filmLink = UrlUtils.buildFullUrl(entity.filmLInk)
                        title = entity.name
                        additionalInfo = entity.additionalInfo
                        lastSeason = entity.lastSeason
                        lastEpisode = entity.lastEpisode
                        // Prefer TMDB artwork (Ember-watched rows). Series → backdrop (landscape,
                        // rendered by the backdrop card); movies → poster. Fall back to HDrezka's
                        // portrait poster for legacy/mobile rows with no TMDB data.
                        tmdbId = entity.tmdbId
                        tmdbIsSeries = entity.tmdbIsSeries
                        tmdbPosterUrl = entity.tmdbPosterUrl
                        tmdbBackdropUrl = entity.tmdbBackdropUrl
                        constFilmType = if (entity.tmdbIsSeries == true) FilmType.SERIES else FilmType.FILM
                        // Prefer the TMDB 16:9 backdrop (movies and series alike) for a uniform
                        // landscape row; fall back to TMDB poster, then HDrezka's poster for legacy
                        // rows that predate TMDB enrichment.
                        posterPath = when {
                            !entity.tmdbBackdropUrl.isNullOrBlank() -> entity.tmdbBackdropUrl
                            !entity.tmdbPosterUrl.isNullOrBlank() -> entity.tmdbPosterUrl
                            else -> UrlUtils.buildFullPosterUrl(entity.posterPath)
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        historyRowAdapter.clear()
                        if (films.isNotEmpty()) historyRowAdapter.addAll(0, films)
                    }
                }
            } catch (e: Exception) {
                ExceptionHelper.catchException(e, this@HomeRowsFragment)
            }
        }
    }

    private fun loadBookmarks() {
        val ctx = context ?: return
        GlobalScope.launch(Dispatchers.IO) {
            try {
                val rows = AppDatabase.getDatabase(ctx).bookmarkDAO()?.getAll().orEmpty()
                val films = rows.take(MAX_ITEMS_PER_ROW).map { entity ->
                    Film(entity.id.toIntOrNull() ?: 0).apply {
                        filmLink = UrlUtils.buildFullUrl(entity.filmLInk)
                        title = entity.name
                        posterPath = UrlUtils.buildFullPosterUrl(entity.posterPath)
                        additionalInfo = entity.additionalInfo
                    }
                }
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        bookmarksRowAdapter.clear()
                        if (films.isNotEmpty()) bookmarksRowAdapter.addAll(0, films)
                    }
                }
            } catch (e: Exception) {
                ExceptionHelper.catchException(e, this@HomeRowsFragment)
            }
        }
    }

    override fun onItemClicked(itemViewHolder: Presenter.ViewHolder?, item: Any?, rowViewHolder: RowPresenter.ViewHolder?, row: Row?) {
        if (item is Film) {
            FragmentOpener.openWithData(this, fragmentListener, item, "film")
        }
    }

    override fun showConnectionError(type: IConnection.ErrorType, errorText: String) {
        val ctx = context ?: return
        ExceptionHelper.showToastError(ctx, type, errorText)
    }
}
