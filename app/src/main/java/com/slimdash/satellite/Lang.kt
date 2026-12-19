package com.slimdash.satellite

import android.content.Context
import android.content.res.Configuration
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EntityMeta
import java.util.Locale

/** Language of the app and of the entity names in Home Assistant: Android's, or the one chosen in the menu. */
object Lang {
    const val AUTO = "auto"

    /** Language code → its own name ([AUTO] is translated by the menu). */
    val CHOICES = listOf(AUTO to "", "fr" to "Français", "en" to "English")

    private lateinit var app: Context

    fun init(context: Context) { app = context.applicationContext }

    /** [base] in the chosen language; unchanged when the app follows Android. */
    fun wrap(base: Context): Context {
        val code = Settings(base).language
        if (code == AUTO) return base
        // Only the language is overridden: the rest (rotation, font size) still follows Android.
        val config = Configuration().apply { fontScale = 0f; setLocale(Locale(code)) }
        return base.createConfigurationContext(config)
    }

    fun string(id: Int): String = wrap(app).getString(id)
}

/**
 * The fields of an entity, with a translated name. Home Assistant finds a renamed entity by its key, which comes
 * from [objectId]: never change an object id, or the entity is replaced by a new one.
 */
fun entityMeta(
    objectId: String,
    nameRes: Int,
    icon: String? = null,
    category: EntityCategory = EntityCategory.NONE,
    deviceClass: String? = null,
) : EntityMeta = object : EntityMeta(objectId, "", icon = icon, category = category, deviceClass = deviceClass) {
    // Read each time: the setup assistant may change the language after the entity is created.
    override val name: String get() = Lang.string(nameRes)
}
