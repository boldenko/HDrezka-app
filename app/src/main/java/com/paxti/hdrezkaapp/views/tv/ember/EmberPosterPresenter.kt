package com.paxti.hdrezkaapp.views.tv.ember

import android.animation.ObjectAnimator
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.leanback.widget.Presenter
import com.bumptech.glide.Glide
import com.paxti.hdrezkaapp.R
import com.paxti.hdrezkaapp.constants.FilmType
import com.paxti.hdrezkaapp.objects.Film

class EmberPosterPresenter : Presenter() {

    override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.card_ember_poster, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
        val film = item as? Film ?: return
        val ctx = viewHolder.view.context
        val v = viewHolder.view

        val poster = v.findViewById<ImageView>(R.id.ember_poster_image)
        val genreBadge = v.findViewById<TextView>(R.id.ember_poster_genre_badge)
        val ratingPill = v.findViewById<LinearLayout>(R.id.ember_poster_rating_pill)
        val ratingText = v.findViewById<TextView>(R.id.ember_poster_rating_text)
        val belowTitle = v.findViewById<TextView>(R.id.ember_poster_below_title)
        val belowMeta = v.findViewById<TextView>(R.id.ember_poster_below_meta)

        val title = film.title?.takeIf { it.isNotBlank() } ?: film.origTitle.orEmpty()
        belowTitle.text = title

        val genreSummary = film.genres?.firstOrNull().orEmpty()
        val parts = listOfNotNull(
            film.year?.takeIf { it.isNotBlank() },
            genreSummary.takeIf { it.isNotBlank() }
        )
        belowMeta.text = if (parts.isNotEmpty()) parts.joinToString(" · ") else film.additionalInfo.orEmpty()
        belowMeta.visibility = if (belowMeta.text.isNullOrBlank()) View.GONE else View.VISIBLE

        val badge = badgeFor(film.constFilmType)
        if (badge != null) {
            genreBadge.text = badge.first
            genreBadge.setTextColor(ContextCompat.getColor(ctx, badge.second))
            genreBadge.visibility = View.VISIBLE
        } else {
            genreBadge.visibility = View.GONE
        }

        val rating = listOf(film.ratingIMDB, film.ratingKP, film.ratingHR, film.ratingWA)
            .firstOrNull { !it.isNullOrBlank() }
        if (rating != null) {
            ratingText.text = rating
            ratingPill.visibility = View.VISIBLE
        } else {
            ratingPill.visibility = View.GONE
        }

        val posterUrl = film.posterPath
        if (!posterUrl.isNullOrBlank()) {
            Glide.with(ctx)
                .load(posterUrl)
                .centerCrop()
                .placeholder(R.drawable.bg_ember_poster_gradient)
                .into(poster)
        } else {
            poster.setImageDrawable(null)
        }

        val card = v.findViewById<View>(R.id.ember_poster_card)
        v.setOnFocusChangeListener { view, hasFocus ->
            animateFocus(view, hasFocus, 1.06f)
            card.isPressed = hasFocus // Force the foreground drawable state
        }
    }

    override fun onUnbindViewHolder(viewHolder: ViewHolder) {
        val poster = viewHolder.view.findViewById<ImageView>(R.id.ember_poster_image)
        Glide.with(viewHolder.view.context).clear(poster)
    }

    private fun badgeFor(type: FilmType?): Pair<String, Int>? = when (type) {
        FilmType.SERIES -> "Series" to R.color.ember_genre_series
        FilmType.FILM -> "Movie" to R.color.ember_genre_movie
        FilmType.ANIME -> "Anime" to R.color.ember_genre_anime
        FilmType.MULTFILMS -> "Cartoon" to R.color.ember_genre_cartoon
        FilmType.TVSHOWS -> "Show" to R.color.ember_genre_show
        null -> null
    }

    private fun animateFocus(view: View, hasFocus: Boolean, peak: Float) {
        val scale = if (hasFocus) peak else 1f
        ObjectAnimator.ofFloat(view, "scaleX", scale).setDuration(140).start()
        ObjectAnimator.ofFloat(view, "scaleY", scale).setDuration(140).start()
    }
}
