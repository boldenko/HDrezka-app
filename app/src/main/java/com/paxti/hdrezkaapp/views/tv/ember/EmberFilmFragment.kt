package com.paxti.hdrezkaapp.views.tv.ember

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.paxti.hdrezkaapp.R
import com.paxti.hdrezkaapp.interfaces.IConnection
import com.paxti.hdrezkaapp.interfaces.OnFragmentInteractionListener
import com.paxti.hdrezkaapp.models.AppDatabase
import com.paxti.hdrezkaapp.objects.EmberEpisodeCard
import com.paxti.hdrezkaapp.objects.Film
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.objects.Stream
import com.paxti.hdrezkaapp.objects.Subtitle
import com.paxti.hdrezkaapp.objects.TmdbHero
import com.paxti.hdrezkaapp.objects.Voice
import com.paxti.hdrezkaapp.presenters.EmberFilmPresenter
import com.paxti.hdrezkaapp.utils.EmberFormat
import com.paxti.hdrezkaapp.utils.ExceptionHelper
import com.paxti.hdrezkaapp.utils.Telemetry
import com.paxti.hdrezkaapp.views.fragments.FilmFragment
import com.paxti.hdrezkaapp.views.tv.player.PlayerActivity
import com.paxti.hdrezkaapp.views.viewsInterface.EmberFilmView

/**
 * Phase 1 of the Ember TV detail screen redesign: TMDB-sourced hero + translator/episode
 * picker. See docs/ember-tv-detail-screen-plan.md. TV-only — mobile keeps using [FilmFragment]
 * unchanged (routed via [com.paxti.hdrezkaapp.utils.FragmentOpener]).
 */
class EmberFilmFragment : Fragment(), EmberFilmView {

    companion object {
        private const val FILM_ARG = "film"
        // Min episode-card width; the grid fits as many equal columns as this allows (the Android
        // analogue of the design's `repeat(auto-fill, minmax(300px, 1fr))`). The design's 300 CSS px
        // is on its 1280-wide canvas; a standard Android TV is ~960dp wide, so the dp-space
        // equivalent that reproduces the mock's 3 columns is ~260dp (960 − 96dp padding = 864dp;
        // 864 / 260 ≈ 3). Verified 3 columns on a 1280×720 TV emulator. Wider panels get 4+.
        private const val EPISODE_CARD_MIN_WIDTH_DP = 260
        private const val EPISODE_GRID_ROW_GAP_DP = 38
        private const val EPISODE_GRID_COL_GAP_DP = 24
    }

    private lateinit var fragmentListener: OnFragmentInteractionListener
    private lateinit var film: Film
    private lateinit var presenter: EmberFilmPresenter

    private var currentTranslations: ArrayList<Voice>? = null
    private var currentActiveTranslationId: String? = null
    private var currentSeasonNumbers: List<Int> = emptyList()
    private var currentActiveSeason: Int = 1
    private var isMovie: Boolean = false
    private var currentHero: TmdbHero? = null

    private lateinit var episodesAdapter: EmberEpisodeAdapter
    private lateinit var episodesLayoutManager: GridLayoutManager
    private var resumeFocusRequested = false

    override fun onAttach(context: Context) {
        super.onAttach(context)
        fragmentListener = context as OnFragmentInteractionListener
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_ember_film, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        film = (arguments?.getSerializable(FILM_ARG) as Film?) ?: Film()

        val density = resources.displayMetrics.density
        val gridView = view.findViewById<RecyclerView>(R.id.ember_episodes_grid)
        // Vertically-flowing wrapping grid nested in the page's NestedScrollView. Nested scrolling
        // is disabled so the grid doesn't fight the outer scroll view; the whole page scrolls as one.
        episodesLayoutManager = GridLayoutManager(requireContext(), 1)
        gridView.layoutManager = episodesLayoutManager
        gridView.isNestedScrollingEnabled = false
        gridView.addItemDecoration(
            EmberGridSpacingDecoration(
                horizontalSpacingPx = (EPISODE_GRID_COL_GAP_DP * density).toInt(),
                verticalSpacingPx = (EPISODE_GRID_ROW_GAP_DP * density).toInt()
            ) { episodesLayoutManager.spanCount }
        )

        // Auto-fit span count from the actual content width — the Android analogue of the design's
        // `repeat(auto-fill, minmax(300px, 1fr))`. Recomputed on every layout pass so it stays
        // correct across TV screen sizes / density.
        val minCardWidthPx = (EPISODE_CARD_MIN_WIDTH_DP * density).toInt()
        gridView.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val available = gridView.width - gridView.paddingStart - gridView.paddingEnd
                if (available <= 0) return
                val span = (available / minCardWidthPx).coerceAtLeast(1)
                if (span != episodesLayoutManager.spanCount) {
                    episodesLayoutManager.spanCount = span
                    gridView.invalidateItemDecorations()
                }
            }
        })

        view.findViewById<FrameLayout>(R.id.ember_translator_chip).setOnClickListener {
            showTranslatorSelector()
        }
        view.findViewById<FrameLayout>(R.id.ember_season_chip).setOnClickListener {
            showSeasonSelector()
        }
        view.findViewById<FrameLayout>(R.id.ember_play_button).setOnClickListener {
            presenter.playMovie()
        }
        view.findViewById<FrameLayout>(R.id.ember_bookmark_chip).setOnClickListener {
            presenter.toggleBookmark()
        }
        view.findViewById<FrameLayout>(R.id.ember_resume_chip).setOnClickListener {
            presenter.resumeWatching()
        }
        view.findViewById<TextView>(R.id.ember_tab_episodes).setOnClickListener { selectTab(Tab.EPISODES) }
        view.findViewById<TextView>(R.id.ember_tab_details).setOnClickListener { selectTab(Tab.DETAILS) }

        presenter = EmberFilmPresenter(this, film)
        episodesAdapter = EmberEpisodeAdapter(null) { card -> presenter.playEpisode(card) }
        gridView.adapter = episodesAdapter

        presenter.resolve(AppDatabase.getDatabase(requireContext()))
    }

    override fun onResume() {
        super.onResume()
        // Coming back from PlayerActivity: history may now point at a newer episode.
        if (::presenter.isInitialized) presenter.refreshResumeState()
    }

    // --- Routing / no-match fallback -----------------------------------------------------
    // Do NOT use Action.NEXT_FRAGMENT_REPLACE (every real call site passes isBackStack=false,
    // so Back would fall through to app-exit logic) and do NOT go through
    // Action.POP_BACK_STACK (an async supportFragmentManager.popBackStack() call whose
    // NEXT_FRAGMENT_HIDE hide-target check would then race it). Instead pop synchronously via
    // popBackStackImmediate() first, then push FilmFragment through the same NEXT_FRAGMENT_HIDE
    // mechanism every other screen already uses. See
    // docs/ember-tv-detail-screen-plan.md, "Routing / no-match fallback".
    override fun onNoTmdbMatch() {
        if (!isAdded) return
        parentFragmentManager.popBackStackImmediate()

        val legacyFragment = FilmFragment()
        val bundle = Bundle().apply { putSerializable(FILM_ARG, film) }
        fragmentListener.onFragmentInteraction(
            null, legacyFragment, OnFragmentInteractionListener.Action.NEXT_FRAGMENT_HIDE,
            true, null, bundle, null, null
        )
    }

    override fun setHero(hero: TmdbHero, film: Film) {
        val view = view ?: return
        view.findViewById<ProgressBar>(R.id.ember_film_loading).visibility = View.GONE
        view.findViewById<NestedScrollView>(R.id.ember_film_content).visibility = View.VISIBLE

        isMovie = !hero.isSeries

        // Stash TMDB enrichment on the Film so it survives into PlayerActivity and gets persisted
        // with the watch-history entry (drives the TMDB artwork in the TV home "История" row).
        film.tmdbId = hero.tmdbId
        film.tmdbIsSeries = hero.isSeries
        film.tmdbPosterUrl = hero.posterUrl
        film.tmdbBackdropUrl = hero.backdropUrl

        val backdrop = view.findViewById<ImageView>(R.id.ember_hero_backdrop)
        val backdropUrl = hero.backdropUrl ?: hero.posterUrl
        if (!backdropUrl.isNullOrBlank()) {
            Glide.with(this).load(backdropUrl).centerCrop().placeholder(R.drawable.bg_ember_backdrop_gradient).into(backdrop)
        } else {
            Glide.with(this).load(R.drawable.bg_ember_backdrop_gradient).centerCrop().into(backdrop)
        }

        view.findViewById<TextView>(R.id.ember_hero_title).text = hero.title?.takeIf { it.isNotBlank() }
            ?: film.title.orEmpty()
        view.findViewById<TextView>(R.id.ember_hero_overview).text = hero.overview?.takeIf { it.isNotBlank() }
            ?: film.description.orEmpty()

        currentHero = hero

        // Kinopoisk rating comes from HDrezka's page (not TMDB), styled with a gold "KP" prefix
        // per the design mock.
        val kp = EmberFormat.kpRating(film.ratingKP)?.let { "KP $it" }
        val metaParts = mutableListOf(
            EmberFormat.rating(hero.voteAverage),
            EmberFormat.voteCount(hero.voteCount).takeIf { it.isNotBlank() },
            kp,
            EmberFormat.year(hero.dateIso)
        )
        if (hero.isSeries) {
            metaParts.add(EmberFormat.seasonsCount(hero.numberOfSeasons))
        } else {
            metaParts.add(EmberFormat.runtime(hero.runtimeMinutes))
        }
        val metaText = EmberFormat.joinMeta(*metaParts.toTypedArray())
        val metaView = view.findViewById<TextView>(R.id.ember_hero_meta)
        val kpIndex = if (kp != null) metaText.indexOf("KP") else -1
        if (kpIndex >= 0) {
            metaView.text = SpannableString(metaText).apply {
                setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(requireContext(), R.color.ember_rating)),
                    kpIndex, kpIndex + 2, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        } else {
            metaView.text = metaText
        }

        bindHeroBadges(view, hero)
        bindDetails(view, hero)

        view.findViewById<FrameLayout>(R.id.ember_play_button).visibility = if (isMovie) View.VISIBLE else View.GONE
        view.findViewById<FrameLayout>(R.id.ember_season_chip).visibility = if (isMovie) View.GONE else View.VISIBLE

        // Tabs: series get Episodes + Details (default Episodes); movies get Details only.
        view.findViewById<TextView>(R.id.ember_tab_episodes).visibility = if (isMovie) View.GONE else View.VISIBLE
        selectTab(if (isMovie) Tab.DETAILS else Tab.EPISODES)
    }

    private enum class Tab { EPISODES, DETAILS }

    private fun selectTab(tab: Tab) {
        val view = view ?: return
        val episodesTab = view.findViewById<TextView>(R.id.ember_tab_episodes)
        val detailsTab = view.findViewById<TextView>(R.id.ember_tab_details)
        val hiColor = ContextCompat.getColor(requireContext(), R.color.ember_text_hi)
        val loColor = ContextCompat.getColor(requireContext(), R.color.ember_text_lo)

        episodesTab.setTextColor(if (tab == Tab.EPISODES) hiColor else loColor)
        detailsTab.setTextColor(if (tab == Tab.DETAILS) hiColor else loColor)

        view.findViewById<FrameLayout>(R.id.ember_episodes_section).visibility =
            if (tab == Tab.EPISODES && !isMovie) View.VISIBLE else View.GONE
        view.findViewById<LinearLayout>(R.id.ember_details_section).visibility =
            if (tab == Tab.DETAILS) View.VISIBLE else View.GONE
    }

    private fun bindHeroBadges(view: View, hero: TmdbHero) {
        val badges = view.findViewById<LinearLayout>(R.id.ember_hero_badges)
        badges.removeAllViews()
        val labels = ArrayList<String>()
        hero.contentRating?.takeIf { it.isNotBlank() }?.let { labels.add(it) }
        labels.addAll(hero.genres.take(2))
        for (label in labels) {
            badges.addView(buildPill(label))
        }
        badges.visibility = if (labels.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun buildPill(text: String): TextView {
        val density = resources.displayMetrics.density
        return TextView(requireContext()).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(requireContext(), R.color.ember_text_hi))
            textSize = 12f
            setBackgroundResource(R.drawable.bg_ember_pill_outline)
            val padH = (10 * density).toInt()
            val padV = (4 * density).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * density).toInt() }
        }
    }

    private fun bindDetails(view: View, hero: TmdbHero) {
        val grid = view.findViewById<LinearLayout>(R.id.ember_details_grid)
        grid.removeAllViews()

        val rows = LinkedHashMap<String, String?>()
        rows["GENRES"] = hero.genres.joinToString(", ").takeIf { it.isNotBlank() }
        rows[if (hero.isSeries) "FIRST AIR DATE" else "RELEASE DATE"] = EmberFormat.date(hero.dateIso)
        if (hero.isSeries) {
            rows["SEASONS · EPISODES"] = "${hero.numberOfSeasons ?: "—"} · ${hero.numberOfEpisodes ?: "—"}"
        } else {
            rows["RUNTIME"] = EmberFormat.runtime(hero.runtimeMinutes)
        }
        rows["STATUS"] = hero.status
        rows[if (hero.isSeries) "NETWORK" else "STUDIO"] = hero.studios.joinToString(", ").takeIf { it.isNotBlank() }
        rows["ORIGINAL LANGUAGE"] = hero.originalLanguage?.uppercase()
        rows["RATING"] = EmberFormat.joinMeta("★ ${EmberFormat.rating(hero.voteAverage)}", EmberFormat.voteCount(hero.voteCount))
        rows["KINOPOISK"] = EmberFormat.kpRating(film.ratingKP)
        rows["CONTENT RATING"] = hero.contentRating
        if (hero.isSeries) {
            rows["CREATED BY"] = hero.creators.joinToString(", ").takeIf { it.isNotBlank() }
        } else {
            rows["DIRECTED BY"] = hero.director
        }

        for ((key, value) in rows) {
            grid.addView(buildDetailRow(key, value?.takeIf { it.isNotBlank() && it != "—" } ?: "—"))
        }

        bindCast(view, hero)
    }

    private fun buildDetailRow(label: String, value: String): View {
        val density = resources.displayMetrics.density
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            val padH = (8 * density).toInt()
            val padV = (10 * density).toInt()
            setPadding(padH, padV, padH, padV)
            // Focusable so the D-pad can walk the (otherwise non-interactive) details list and the
            // NestedScrollView auto-scrolls it into view on a TV remote.
            isFocusable = true
            isFocusableInTouchMode = true
            foreground = ContextCompat.getDrawable(requireContext(), R.drawable.ember_card_focus_bg)
        }
        val labelView = TextView(requireContext()).apply {
            text = label
            setTextColor(ContextCompat.getColor(requireContext(), R.color.ember_text_lo))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams((240 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val valueView = TextView(requireContext()).apply {
            text = value
            setTextColor(ContextCompat.getColor(requireContext(), R.color.ember_text_mid))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(labelView)
        row.addView(valueView)
        return row
    }

    private fun bindCast(view: View, hero: TmdbHero) {
        val castRow = view.findViewById<LinearLayout>(R.id.ember_details_cast)
        val castHeader = view.findViewById<TextView>(R.id.ember_details_cast_header)
        castRow.removeAllViews()
        if (hero.cast.isEmpty()) {
            castHeader.visibility = View.GONE
            castRow.visibility = View.GONE
            return
        }
        castHeader.visibility = View.VISIBLE
        castRow.visibility = View.VISIBLE
        val inflater = layoutInflater
        // Cap to what comfortably fits the row (non-scrolling, informational).
        for (member in hero.cast.take(8)) {
            val card = inflater.inflate(R.layout.card_ember_cast, castRow, false)
            card.isFocusable = true
            card.isFocusableInTouchMode = true
            card.foreground = ContextCompat.getDrawable(requireContext(), R.drawable.ember_card_focus_bg)
            card.findViewById<TextView>(R.id.ember_cast_name).text = member.name
            card.findViewById<TextView>(R.id.ember_cast_character).text = member.character.orEmpty()
            val avatar = card.findViewById<ImageView>(R.id.ember_cast_avatar)
            if (!member.profileUrl.isNullOrBlank()) {
                Glide.with(this).load(member.profileUrl).circleCrop()
                    .placeholder(R.drawable.bg_ember_backdrop_gradient).into(avatar)
            } else {
                Glide.with(this).load(R.drawable.bg_ember_backdrop_gradient).circleCrop().into(avatar)
            }
            castRow.addView(card)
        }
    }

    override fun setResumeState(season: Int, episode: Int) {
        val view = view ?: return
        val chip = view.findViewById<FrameLayout>(R.id.ember_resume_chip)
        view.findViewById<TextView>(R.id.ember_resume_chip_text).text =
            getString(R.string.ember_resume_chip_format, season, episode)
        chip.visibility = View.VISIBLE
        // Land initial D-pad focus on "Continue" for a returning viewer (legacy TV screen's
        // continue-watching button did the same) — but only once, not on onResume refreshes.
        if (!resumeFocusRequested) {
            resumeFocusRequested = true
            chip.requestFocus()
        }
    }

    override fun setBookmarkState(isBookmarked: Boolean) {
        view?.findViewById<TextView>(R.id.ember_bookmark_chip_text)?.setText(
            if (isBookmarked) R.string.ember_bookmark_remove else R.string.ember_bookmark_add
        )
    }

    override fun setTranslations(translations: ArrayList<Voice>?, active: Voice) {
        currentTranslations = translations
        currentActiveTranslationId = active.id
        view?.findViewById<TextView>(R.id.ember_translator_chip_text)?.text = active.name ?: active.id.orEmpty()
    }

    override fun setEpisodesLoading(loading: Boolean) {
        view?.findViewById<ProgressBar>(R.id.ember_episodes_loading)?.visibility = if (loading) View.VISIBLE else View.GONE
    }

    override fun setSeasons(seasonNumbers: List<Int>, activeSeason: Int) {
        currentSeasonNumbers = seasonNumbers
        currentActiveSeason = activeSeason
        view?.findViewById<TextView>(R.id.ember_season_chip_text)?.text =
            getString(R.string.ember_season_chip_format, activeSeason)
    }

    override fun setEpisodes(cards: List<EmberEpisodeCard>) {
        episodesAdapter.setItems(cards)
    }

    override fun showUnavailableEpisodeMessage() {
        val ctx = context ?: return
        Toast.makeText(ctx, R.string.episode_unavailable_translation, Toast.LENGTH_SHORT).show()
    }

    override fun showQualityPicker(streams: ArrayList<Stream>, translation: Voice, card: EmberEpisodeCard?) {
        val ctx = context ?: return
        val qualities = streams.map { it.quality }
        AlertDialog.Builder(ctx, R.style.Theme_AppCompat_Dialog_Alert)
            .setTitle(R.string.select_quality)
            .setAdapter(ArrayAdapter(ctx, R.layout.simple_list_item, qualities)) { _, which ->
                presenter.openSelectedStream(streams[which], translation, false, card)
            }
            .create()
            .show()
    }

    override fun openStream(stream: Stream, translation: Voice, subtitle: Subtitle?, isDownload: Boolean, card: EmberEpisodeCard?) {
        val ctx = context ?: return

        // Mirrors FilmFragment's full TV playback branch (including the SettingsData.isPlayer
        // external-player gate) rather than only the PlayerActivity half — see
        // docs/ember-tv-detail-screen-plan.md, new fragment section.
        Telemetry.event("play_start", "player" to if (SettingsData.isPlayer == false) "tv_exo" else "external")
        if (SettingsData.isPlayer == false) {
            val intent = Intent(ctx, PlayerActivity::class.java)
            intent.putExtra(PlayerActivity.FILM, film)
            intent.putExtra(PlayerActivity.STREAM, stream)
            intent.putExtra(PlayerActivity.TRANSLATION, translation)
            if (subtitle != null) {
                intent.putExtra(PlayerActivity.SUBTITLE, subtitle)
            }
            startActivity(intent)
        } else {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(stream.url))
            intent.setDataAndType(Uri.parse(stream.url), "video/*")
            intent.putExtra("title", film.title ?: film.origTitle ?: "")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(ctx, R.string.no_player, Toast.LENGTH_LONG).show()
            }
        }

        presenter.updateWatchLater()
    }

    override fun showConnectionError(type: IConnection.ErrorType, errorText: String) {
        val ctx = context ?: return
        ExceptionHelper.showToastError(ctx, type, errorText)
    }

    private fun showTranslatorSelector() {
        val ctx = context ?: return
        val translations = currentTranslations ?: return
        val items = translations.mapNotNull { t -> t.id?.let { it to (t.name ?: it) } }
        EmberSelectorDialog.show(ctx, getString(R.string.title_translators), items, currentActiveTranslationId) { id ->
            translations.firstOrNull { it.id == id }?.let { translation ->
                currentActiveTranslationId = id
                view?.findViewById<TextView>(R.id.ember_translator_chip_text)?.text = translation.name ?: id
                presenter.selectTranslation(translation)
            }
        }
    }

    private fun showSeasonSelector() {
        val ctx = context ?: return
        if (currentSeasonNumbers.isEmpty()) return
        val items = currentSeasonNumbers.map { n -> n.toString() to getString(R.string.ember_season_chip_format, n) }
        EmberSelectorDialog.show(ctx, getString(R.string.title_seasons), items, currentActiveSeason.toString()) { id ->
            val seasonNumber = id.toIntOrNull() ?: return@show
            currentActiveSeason = seasonNumber
            view?.findViewById<TextView>(R.id.ember_season_chip_text)?.text =
                getString(R.string.ember_season_chip_format, seasonNumber)
            presenter.selectSeason(seasonNumber)
        }
    }
}

/**
 * Even column/row gaps for the episode grid ([GridLayoutManager] adds none itself). Reads the
 * live span count each pass so it stays correct after the auto-fit recomputation. Uses the
 * standard even-spacing offsets so every column ends up the same width.
 */
private class EmberGridSpacingDecoration(
    private val horizontalSpacingPx: Int,
    private val verticalSpacingPx: Int,
    private val spanCountProvider: () -> Int
) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val span = spanCountProvider().coerceAtLeast(1)
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        val column = position % span
        outRect.left = column * horizontalSpacingPx / span
        outRect.right = horizontalSpacingPx - (column + 1) * horizontalSpacingPx / span
        if (position >= span) outRect.top = verticalSpacingPx
    }
}
