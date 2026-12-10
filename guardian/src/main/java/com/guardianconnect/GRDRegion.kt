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
