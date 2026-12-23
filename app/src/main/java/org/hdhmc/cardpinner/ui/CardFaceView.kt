package org.hdhmc.cardpinner.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.withStyledAttributes
import androidx.core.graphics.toColorInt
import org.hdhmc.cardpinner.R
import org.hdhmc.cardpinner.model.CardItem

/**
 * A card face with the proportions of a payment card. Shows tsmclient's card face image when
 * one has been synced, otherwise a generated face coloured by card type.
 */
class CardFaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val image: ImageView
    private val name: TextView
    private val number: TextView
    private val placeholder: TextView
    private val selectedBadge: ImageView
    private val aspect: Float
    private val compact: Boolean
    private val radius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics)

    init {
        LayoutInflater.from(context).inflate(R.layout.view_card_face, this, true)
        image = findViewById(R.id.faceImage)
        name = findViewById(R.id.faceName)
        number = findViewById(R.id.faceNumber)
        placeholder = findViewById(R.id.facePlaceholder)
        selectedBadge = findViewById(R.id.faceSelected)
        var styledAspect = 1.586f
        var styledCompact = false
        context.withStyledAttributes(attrs, R.styleable.CardFaceView) {
            styledAspect = getFloat(R.styleable.CardFaceView_faceAspectRatio, 1.586f).coerceAtLeast(0.5f)
            styledCompact = getBoolean(R.styleable.CardFaceView_faceCompact, false)
        }
        aspect = styledAspect
        compact = styledCompact
        if (compact) {
            val padding = (6 * resources.displayMetrics.density).toInt()
            name.setPadding(padding, padding, padding, padding)
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            name.maxLines = 2
            placeholder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            selectedBadge.visibility = View.GONE
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (width / aspect).toInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        )
    }

    /** Placeholder for "no card pinned". */
    fun showEmpty() {
        setBackgroundResource(R.drawable.bg_card_face_empty)
        image.setImageDrawable(null)
        image.visibility = View.GONE
        name.visibility = View.GONE
        number.visibility = View.GONE
        placeholder.visibility = View.VISIBLE
        selectedBadge.visibility = View.GONE
    }

    /**
     * Shows [card]. [art] is the synced face; without it a generated face carries the name.
     * A bank card face always shows its number suffix, as tsmclient does.
     */
    fun show(card: CardItem, art: Bitmap?, selected: Boolean = false) {
        placeholder.visibility = View.GONE
        selectedBadge.visibility = if (selected && !compact) View.VISIBLE else View.GONE
        val masked = card.maskedNumber()
        if (art != null) {
            background = null
            image.setImageBitmap(art)
            image.visibility = View.VISIBLE
            name.visibility = View.GONE
            number.setTextColor(parseColor(card.frontColor) ?: Color.WHITE)
        } else {
            background = generatedBackground(card)
            image.setImageDrawable(null)
            image.visibility = View.GONE
            name.text = card.displayName()
            name.visibility = View.VISIBLE
            number.setTextColor(Color.WHITE)
        }
        number.text = masked
        number.visibility = if (masked != null && !compact) View.VISIBLE else View.GONE
    }

    private fun parseColor(value: String): Int? =
        value.takeIf { it.isNotBlank() }?.let { runCatching { it.toColorInt() }.getOrNull() }

    private fun generatedBackground(card: CardItem): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, faceGradientColors(card)).apply {
            cornerRadius = radius
        }
}

/** Gradient of a generated card face by card type; launcher shortcut icons use the same colours. */
internal fun faceGradientColors(card: CardItem): IntArray = when {
    card.isBankCard -> intArrayOf(0xFF2B3A55.toInt(), 0xFF51678F.toInt())
    card.isTransCard -> intArrayOf(0xFF0F766E.toInt(), 0xFF2BB5A4.toInt())
    card.isMiFareCard -> intArrayOf(0xFF5B21B6.toInt(), 0xFF9F7AEA.toInt())
    else -> intArrayOf(0xFF475569.toInt(), 0xFF8A99AD.toInt())
}
