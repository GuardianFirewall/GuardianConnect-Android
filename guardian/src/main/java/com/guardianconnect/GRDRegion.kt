package com.guardianconnect

import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.guardianconnect.util.Constants.Companion.GRD_AUTOMATIC_REGION
import kotlin.text.uppercase

class GRDRegion {
    private val TAG = GRDRegion::class.java.simpleName

    @SerializedName("continent")
    var continent: String? = null

    @SerializedName("country-iso-code")
    var countryIsoCode: String? = null
    @SerializedName("name")
    var name: String? = null

    @SerializedName("name-pretty")
    var namePretty: String? = null

    @SerializedName("cities")    var cities: List<GRDRegion>? = null

    @SerializedName("region-precision")
    var regionPrecision: String? = null

    @SerializedName("longitude")
    var longitude: Double? = null

    @SerializedName("latitude")
    var latitude: Double? = null

    @SerializedName("country")
    var country: String? = null

    @SerializedName("server-count")
    var serverCount: Int? = null

    @SerializedName("smart-routing-proxy-servers")
    var smartRoutingProxyServers: Int? = null

    @SerializedName("smart-routing-proxy-state")
    var smartRoutingProxyState: String? = null

    @SerializedName("multihop-exit-names")
    var multihopExitNames: List<String>? = null

    var isAutomatic: Boolean = false

    var timeZoneName: String? = null

    companion object {
        const val kGRDMultihopExitRegionDisabled = "disabled"

        val typeToken = object :  TypeToken<GRDRegion>() {}.type
        fun automaticRegion(): GRDRegion {
            val auto = GRDRegion()
            auto.continent = GRD_AUTOMATIC_REGION
            auto.name = GRD_AUTOMATIC_REGION
            auto.namePretty = GRD_AUTOMATIC_REGION
            auto.isAutomatic = true
            return auto
        }
    }

    fun multihopExitRegionName(): String {
        if (this.multihopExitNames?.isEmpty() == true) {
            return kGRDMultihopExitRegionDisabled
        }

        //
        // Note from CJ  2026-12-09
        // TODO: this is probably way too naïve still and needs to be reviewed again
        return this.multihopExitNames?.first() ?: kGRDMultihopExitRegionDisabled
    }

    fun emojiFlag(): String {
        // 1. It first checks if the string consists of only 2 characters: ISO 3166-1 alpha-2 two-letter country codes (https://en.wikipedia.org/wiki/Regional_Indicator_Symbol).
        if (this.countryIsoCode?.length != 2) {
            return ""
        }

        val countryCodeCaps = this.countryIsoCode!!.uppercase() // upper case is important because we are calculating offset
        val firstLetter = Character.codePointAt(countryCodeCaps, 0) - 0x41 + 0x1F1E6
        val secondLetter = Character.codePointAt(countryCodeCaps, 1) - 0x41 + 0x1F1E6

        // 2. It then checks if both characters are alphabet
        if (!countryCodeCaps[0].isLetter() || !countryCodeCaps[1].isLetter()) {
            return ""
        }

        return String(Character.toChars(firstLetter)) + String(Character.toChars(secondLetter))
    }

    override fun equals(other: Any?): Boolean {
        if (other !is GRDRegion) return false

        return (this.name == other.name && this.namePretty == other.namePretty)
    }
}
