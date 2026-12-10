package com.guardianconnect.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.ToNumberPolicy
import com.google.gson.reflect.TypeToken
import com.guardianconnect.GRDClientRule
import com.guardianconnect.GRDCredential
import com.guardianconnect.GRDDeviceFilterConfigBlocklist
import com.guardianconnect.GRDPEToken
import com.guardianconnect.GRDRegion
import com.guardianconnect.GRDSubscriberCredential
import com.guardianconnect.GRDTransportProtocol
import com.guardianconnect.GRDWireGuardConfiguration
import com.guardianconnect.R
import com.guardianconnect.api.IOnApiResponse
import com.guardianconnect.api.Repository
import com.guardianconnect.billing.GRDBillingManager
import com.guardianconnect.managers.GRDConnectManager
import com.guardianconnect.managers.GRDCredentialManager
import com.guardianconnect.managers.GRDServerFeatureEnvironment
import com.guardianconnect.managers.GRDServerManager
import com.guardianconnect.model.GRDSubscriberCredentialValidationMethod
import com.guardianconnect.model.TimeZoneNotification
import com.guardianconnect.model.TunnelModel
import com.guardianconnect.model.api.*
import com.guardianconnect.util.Constants
import com.guardianconnect.util.Constants.Companion.APITYPETOKENARRAY
import com.guardianconnect.util.Constants.Companion.GRD_CONNECT_CLIENT_RULES_DATA
import com.guardianconnect.util.Constants.Companion.GRD_CONNECT_MULTIHOP_ENABLED
import com.guardianconnect.util.Constants.Companion.GRD_CONNECT_USER_PREFERRED_DNS_SERVERS
import com.guardianconnect.util.Constants.Companion.GRD_CONNECT_USER_PREFERRED_EXIT_REGION
import com.guardianconnect.util.Constants.Companion.GRD_WIREGUARD
import com.guardianconnect.util.Constants.Companion.kGRDLastKnownAutomaticRegion
import com.guardianconnect.util.Constants.Companion.kGRDSmartProxyRoutingEnabled
import com.guardianconnect.util.Constants.Companion.kGRDStealthModeEnabled
import com.guardianconnect.util.ErrorMessages
import com.guardianconnect.util.GRDLogger
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.Reader
import java.io.StringReader
import java.util.TimeZone


@SuppressLint("StaticFieldLeak")
object GRDVPNHelper {
    private val TAG = GRDVPNHelper::class.java.simpleName
    private var context: Context? 			= null
	private val generalGson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()
    var connectAPIHostname: String 			= ""
    var connectPublishableKey: String 		= ""
    var tunnelName: String 					= ""
    var validForDays: Long 					= 60
    var preferBetaCapableServers: Boolean? 	= null
    var vpnServerFeatureEnvironment: GRDServerFeatureEnvironment? = null
    private var regionPrecision: String?	= null
    var excludeLANTraffic: Boolean? 		= true
    var iapApplicationId: String? 			= null
    var allowedProductIds: List<String>? 	= mutableListOf()
    internal val _timezoneChannel 			= Channel<TimeZoneNotification>()
    val timezoneChannel 					= _timezoneChannel.receiveAsFlow()
    var preferredValidationMethod: GRDSubscriberCredentialValidationMethod = GRDSubscriberCredentialValidationMethod.Invalid
    var customSubscriberCredentialAuthKeys: MutableMap<String, Any>? = null


    fun initHelper(context: Context) {
        GRDVPNHelper.context = context
        preferBetaCapableServers = false
        vpnServerFeatureEnvironment = GRDServerFeatureEnvironment.ServerFeatureEnvironmentProduction
        excludeLANTraffic = GRDConnectManager.getSharedPrefs().getBoolean(Constants.kGRDExcludeLANTraffic, true)

        val savedPrecision = GRDConnectManager.getSharedPrefs().getString(Constants.kGRDPreferredRegionPrecision, null)
        if (!savedPrecision.isNullOrEmpty()) {
            regionPrecision = savedPrecision
            when (regionPrecision) {
                Constants.kGRDRegionPrecisionDefault -> {}
                Constants.kGRDRegionPrecisionCity -> {}
                Constants.kGRDRegionPrecisionCountry -> {}
                Constants.kGRDRegionPrecisionCityByCountry -> {}
                else -> {
                    Log.d(
                        TAG,
                        "Preferred region precision '$regionPrecision' does not match any of the known constants!"
                    )
                }
            }
        }
        observeStatus()
    }

	private fun observeStatus() {
		GRDConnectManager.getCoroutineScope().launch {
			grdStatusFlow.collect {
				when (it) {
					GRDVPNHelperStatus.CONNECTED -> {
						handleOkHttpClient()
					}

					GRDVPNHelperStatus.DISCONNECTED -> {
						handleOkHttpClient()
					}

					GRDVPNHelperStatus.ERROR_CONNECTING -> {
						handleOkHttpClient()
					}
					else -> {}
				}
			}
		}
	}

    fun checkTimeZoneChanged() {
        val currentTimeZone = TimeZone.getDefault().id
        val currentGRDRegion = if (GRDServerManager.getPreferredRegion() != null) {
            GRDServerManager.getPreferredRegion()
        } else {
            GRDRegion.automaticRegion()
        }
        currentGRDRegion?.timeZoneName = currentTimeZone
        GRDLogger.d(TAG, "checkTimeZoneChanged currentTimeZone: ${currentTimeZone}")
        val lastKnownTimeZoneString =
            GRDConnectManager.getSharedPrefs().getString(kGRDLastKnownAutomaticRegion, null)
        val lastKnownTimeZone = Gson().fromJson(lastKnownTimeZoneString, GRDRegion::class.java)

        if (lastKnownTimeZone != null && lastKnownTimeZone.timeZoneName != currentGRDRegion?.timeZoneName) {
            val notification        = TimeZoneNotification()
            notification.changed    = true
            notification.oldRegion  = lastKnownTimeZone
            notification.newRegion  = currentGRDRegion
            GRDLogger.d(TAG, "checkTimeZoneChanged timeZoneNotification: old: ${notification.oldRegion?.timeZoneName} new: ${notification.newRegion?.timeZoneName}")
            //
            // Note from CJ 2024-11-06
            // Remove the last known automatic region from shared preferences prior to
            // posting the notification in order to ensure that the app is only notified once
            GRDConnectManager.getSharedPrefsEditor().remove(kGRDLastKnownAutomaticRegion)?.apply()
            _timezoneChannel.trySend(notification)
        }
    }

    fun setRegionPrecision(precision: String) {
		regionPrecision = precision
		if (precision == Constants.kGRDRegionPrecisionDefault) {
			GRDConnectManager.getSharedPrefsEditor().remove(Constants.kGRDPreferredRegionPrecision)?.apply()
			return
		}

        GRDConnectManager.getSharedPrefsEditor().putString(Constants.kGRDPreferredRegionPrecision, precision)?.apply()
    }

    fun setAppExceptions(apps: ArrayList<String>?) {
        if (apps == null) {
            GRDConnectManager.getSharedPrefsEditor().remove(Constants.kGRDAppExceptionsPackageNames)?.apply()

        } else {
			val jsonString = Gson().toJson(apps)
			GRDConnectManager.getSharedPrefsEditor().putString(Constants.kGRDAppExceptionsPackageNames, jsonString)?.apply()
        }
    }

    fun getAppExceptions(): ArrayList<String> {
        val jsonString = GRDConnectManager.getSharedPrefs().getString(Constants.kGRDAppExceptionsPackageNames, null)
        val type = object : TypeToken<ArrayList<String>>() {}.type
        val gson = Gson()
        return gson.fromJson(jsonString, type) ?: ArrayList()
    }

    fun setExcludeLANTraffic(shouldExclude: Boolean) {
        excludeLANTraffic = shouldExclude
        val localExcludeLANTraffic = excludeLANTraffic as Boolean
        GRDConnectManager.getSharedPrefsEditor().putBoolean(Constants.kGRDExcludeLANTraffic, localExcludeLANTraffic)?.apply()
    }

	fun setPreferredDNSServer(dnsServerNumber: String) {
		GRDConnectManager.getSharedPrefsEditor().putString(
			GRD_CONNECT_USER_PREFERRED_DNS_SERVERS,
			dnsServerNumber
		)?.apply()
	}

	fun getPreferredDNSServers(): String? {
		return GRDConnectManager.getSharedPrefs().getString(GRD_CONNECT_USER_PREFERRED_DNS_SERVERS, null)
	}

	fun smartProxyRoutingEnabled(): Boolean {
		return GRDConnectManager.getSharedPrefs().getBoolean(kGRDSmartProxyRoutingEnabled, false)
	}

	fun setSmartProxyRoutingEnabled(enabled: Boolean) {
		GRDConnectManager.getSharedPrefsEditor().putBoolean(kGRDSmartProxyRoutingEnabled, enabled)
		if (isTunnelRunning()) {
			GRDConnectManager.getCoroutineScope().launch {
				disconnectVPNTunnel()
				connectVPNTunnel()
			}
		}
	}

	fun stealthModeEnabled(): Boolean {
		return GRDConnectManager.getSharedPrefs().getBoolean(kGRDStealthModeEnabled, false)
	}

	fun setStealthModeEnabled(enabled: Boolean) {
		GRDConnectManager.getSharedPrefsEditor().putBoolean(kGRDStealthModeEnabled,enabled)
		if (isTunnelRunning()) {
			GRDConnectManager.getCoroutineScope().launch {
				disconnectVPNTunnel()
				connectVPNTunnel()
			}
		}
	}

	fun multihopEnabled(): Boolean {
		val state = GRDConnectManager.getSharedPrefs().getBoolean(GRD_CONNECT_MULTIHOP_ENABLED, false)
		return state
	}

	fun setMultihopEnabled(enabled: Boolean) {
		GRDConnectManager.getSharedPrefsEditor().putBoolean(GRD_CONNECT_MULTIHOP_ENABLED, enabled)?.apply()
	}

	fun preferredMultihopExitRegion(): GRDRegion? {
		val encodedExitRegion = GRDConnectManager.getSharedPrefs().getString(GRD_CONNECT_USER_PREFERRED_EXIT_REGION, null)
		if (encodedExitRegion == null) {
			return null
		}

		val exitRegion: GRDRegion = generalGson.fromJson(encodedExitRegion, GRDRegion.typeToken)
		return exitRegion
	}

	fun clearPreferredMultihopExitRegion() {
		GRDConnectManager.getSharedPrefsEditor().remove(GRD_CONNECT_USER_PREFERRED_EXIT_REGION)
	}

	fun setPreferredMultihopExitRegion(exitRegion: GRDRegion?): String? {
		var exitRegionName = ""

		if (exitRegion != null) {
			val preferredRegion = GRDServerManager.getPreferredRegion()
			if (exitRegion == preferredRegion) {
				return "The multihop exit region '${exitRegion.namePretty}' must not match the preferred VPN tunnel region '{${preferredRegion.namePretty}}. Please change your VPN tunnel region selection or change your preferred multihop exit region'"
			}

			val encodedRegion = generalGson.toJson(exitRegion)
			GRDConnectManager.getSharedPrefsEditor().putString(GRD_CONNECT_USER_PREFERRED_EXIT_REGION, encodedRegion)?.apply()
			exitRegionName = exitRegion.multihopExitRegionName()

		} else {
			exitRegionName = GRDRegion.kGRDMultihopExitRegionDisabled
		}

		val mainCredentials = GRDCredentialManager().getMainCredentials()
		if (mainCredentials?.canSendSGWAPIRequests() == true) {
			Repository.instance.setMultihopExitRegion(exitRegionName, mainCredentials.clientId.toString(), mainCredentials.apiAuthToken.toString(), object : IOnApiResponse {
				override fun onSuccess(any: Any?) {
					//
					// Note from CJ 2026
					// No-op for the time being as the data coming
					// back here isn't all that interesting
				}

				override fun onError(error: String?) {
					GRDLogger.e(TAG, "Failed to set multihop exit region: $error")
				}
			})
		}

		return null
	}

	fun getAllClientRules(): List<GRDClientRule>? {
		val allClientRules = mutableListOf<GRDClientRule>()
		val rulesJSON = GRDConnectManager.getSharedPrefs().getString(GRD_CONNECT_CLIENT_RULES_DATA, null) ?: return null
		val gson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()
		val rulesRaw: List<Map<String, Any>> = gson.fromJson(rulesJSON, APITYPETOKENARRAY)
		for (encodedRule: Map<String,Any> in rulesRaw) {
			val rule = GRDClientRule.initFromMap(encodedRule)
			allClientRules.add(rule)
		}

		return allClientRules.toList()
	}

	fun indexOfClientRuleInAllClientRules(clientRule: GRDClientRule, allClientRules: List<GRDClientRule>): Int {
		var index = 0
		for (rule: GRDClientRule in allClientRules) {
			if (rule.equals(clientRule)) {
				return index
			}

			index++
		}

		return -1
	}

	fun addClientRule(clientRule: GRDClientRule) {
		var mutableClientRules = getAllClientRules()?.toMutableList()
		if (mutableClientRules == null) {
			mutableClientRules = mutableListOf()
		}

		val index = indexOfClientRuleInAllClientRules(clientRule, mutableClientRules)
		if (index != -1) {
			mutableClientRules[index] = clientRule

		} else {
			mutableClientRules.add(clientRule)
		}

		storeClientRules(mutableClientRules)
	}

	fun removeClientRule(clientRule: GRDClientRule) {
		val mutableClientRules = getAllClientRules()?.toMutableList()
		if (mutableClientRules == null) {
			return
		}

		val index = indexOfClientRuleInAllClientRules(clientRule, mutableClientRules)
		if (index == -1) {
			return
		}

		mutableClientRules.removeAt(index)
		storeClientRules(mutableClientRules)
	}

	fun storeClientRules(clientRules: List<GRDClientRule>) {
		val encodedClientRules = mutableListOf<Map<String,Any>>()
		for (rule: GRDClientRule in clientRules) {
			val encodedRule = rule.encodeToMap()
			encodedClientRules.add(encodedRule)
		}
		val encoded = Gson().toJson(encodedClientRules)
		GRDConnectManager.getSharedPrefsEditor().putString(GRD_CONNECT_CLIENT_RULES_DATA, encoded)?.apply()
	}

	fun apiPortableClientRules(clientRules: List<GRDClientRule>): List<Map<String, Any>> {
		val portable = mutableListOf<Map<String, Any>>()
		for (rule: GRDClientRule in clientRules) {
			val encodedRule = rule.encodeToMap().toMutableMap()
			encodedRule.remove("match-port")
			encodedRule.remove("rule-id")
			encodedRule.remove("multihop-exit-region")
			portable.add(encodedRule)
		}

		return portable
	}

	fun allRegions(onRegionListener: GRDServerManager.OnRegionListener) {
		val serverManager = GRDServerManager()
		serverManager.preferBetaCapableServers = preferBetaCapableServers
		serverManager.vpnServerFeatureEnvironment = vpnServerFeatureEnvironment
		serverManager.regionPrecision = regionPrecision
		serverManager.returnAllAvailableRegions(onRegionListener)
	}

    suspend fun disconnectVPNTunnel() {
        try {
            grdStatusFlow.emit(GRDVPNHelperStatus.DISCONNECTING)
            getActiveTunnel()?.setStateAsync(Tunnel.State.DOWN)
            grdStatusFlow.emit(GRDVPNHelperStatus.DISCONNECTED)

        } catch (t: Throwable) {
            grdErrorFlow.emit("Error stopping tunnel! " + t.stackTraceToString())
        }
    }

	fun isTunnelRunning(): Boolean {
		val runningTunnel = getActiveTunnel()
		return (runningTunnel != null && runningTunnel.state == Tunnel.State.UP)
	}

	fun getActiveTunnel(): TunnelModel? {
		return GRDConnectManager.getTunnelManager().tunnelMap[tunnelName]
	}

	/**
	 * Prepare to establish a VPN connection. This method returns null if the VPN application is
	 * already prepared or if the user has previously consented to the VPN application.
	 * Otherwise, it returns an Intent to a system activity.
	 * The application should launch the activity using Activity.startActivityForResult to get itself prepared.
	 * The activity may pop up a dialog to require user action, and the result will come back via its Activity.onActivityResult.
	 * If the result is Activity.RESULT_OK, the application becomes prepared and is granted to use other methods in this class.
	 * Only one application can be granted at the same time.
	 * The right is revoked when another application is granted.
	 * The application losing the right will be notified via its onRevoke.
	 * Unless it becomes prepared again, subsequent calls to other methods in this class will fail
	 * The user may disable the VPN at any time while it is activated, in which case this method
	 * will return an intent the next time it is executed to obtain the user's consent again.
	 */
	fun getIntentVpnPermissions(context: Context): Intent? = GoBackend.VpnService.prepare(context)

	suspend fun connectVPNTunnel() {
		// Check if the user had already granted the permission to set the VPN profile
		val intent = GoBackend.VpnService.prepare(context)
		when {
			// in case the permission was not yet granted emit the intent so that the
			// OS can be asked to present the modal alert
			intent != null -> grdVPNPermissionFlow.emit(intent)

			// Ensure that a tunnel name has been set
			tunnelName.isEmpty() -> grdErrorFlow.emit("Tunnel name should not be empty!")

			// Check if VPN credentials are already present in the GRDCredentialManager
			else -> GRDCredentialManager().getMainCredentials().let {
				if (activeConnectionPossible(it)) {
					val stealthModeEnabled = stealthModeEnabled()
					val configString = it.let {
						val appExceptionsList = getAppExceptions()
						val preferredDNSServers = getPreferredDNSServers()
						val smartRoutingProxyEnabled = smartProxyRoutingEnabled()

						GRDWireGuardConfiguration.getWireGuardConfigString(it!!, preferredDNSServers, smartRoutingProxyEnabled, appExceptionsList, excludeLANTraffic ?: true, stealthModeEnabled)
					}

					if (stealthModeEnabled) {
						GRDConnectManager.getCoroutineScope().launch {
							if (configString.isNotEmpty()) {
								connectTunnel(configString, stealthModeEnabled)

							} else {
								grdErrorFlow.emit("Failed to create a valid WireGuard configuration for the main credential")
							}
						}

					} else {
						Repository.instance.initSGWServer(it!!.hostname.toString())
						Repository.instance.getServerStatusForDeviceId(it.clientId.toString(), object : IOnApiResponse {
							override fun onSuccess(any: Any?) {
								GRDConnectManager.getCoroutineScope().launch {
									if (configString.isNotEmpty()) {
										connectTunnel(configString, stealthModeEnabled)

									} else {
										grdErrorFlow.emit("Failed to create a valid WireGuard configuration for the main credential")
									}
								}
							}

							override fun onError(error: String?) {
								GRDConnectManager.getCoroutineScope().launch {
									grdErrorFlow.emit("SGW credential no longer valid on '${it.hostname}': {$error}")
								}
							}
						})
					}

				} else {
					// No VPN credentials exist yet
					configureFirstTimeUserAndConnect(
						object : IOnApiResponse {
							override fun onSuccess(any: Any?) {
								val configString = any as String
								Log.d(TAG, configString)
							}

							override fun onError(error: String?) {
								error?.let { it1 ->
									GRDConnectManager.getCoroutineScope().launch {
										grdErrorFlow.emit(it1)
									}
								}
							}
						}
					)
				}
			}
		}
	}

	suspend fun connectTunnel(configString: String, stealthModeEnabled: Boolean) {
		val inputString: Reader = StringReader(configString)
		val reader = BufferedReader(inputString)
		try {
			val config: Config = Config.parse(reader)
			if (tunnelName.isNotEmpty()) {
				GRDConnectManager.getTunnelManager().create(tunnelName, config)
				GRDLogger.d(TAG, "Creating tunnel...")
				if (GRDConnectManager.getBackend() is GoBackend) {
					val tunnel = GRDConnectManager.getTunnelManager().tunnelMap[tunnelName]
					if (stealthModeEnabled) {
						GRDLogger.i(TAG, "Stealth mode enabled, skipping server-status")
						try {
							grdStatusFlow.emit(GRDVPNHelperStatus.CONNECTING)
							tunnel?.setStateAsync(Tunnel.State.UP)
							grdStatusFlow.emit(GRDVPNHelperStatus.CONNECTED)

						} catch (e: Throwable) {
							val wireGuardError = ErrorMessages[e]
							e.message?.let {
								grdErrorFlow.emit("Failed to connect WireGuard VPN tunnel: $wireGuardError")
							}
							val message = context?.getString(R.string.starting_error, wireGuardError)
							Log.e(TAG, message, e)
						}

					} else {
						Repository.instance.getServerStatus(object : IOnApiResponse {
							override fun onSuccess(any: Any?) {
								val serverStatusOK = any as Boolean
								GRDConnectManager.getCoroutineScope().launch {
									if (serverStatusOK) {
										grdStatusFlow.emit(GRDVPNHelperStatus.SERVER_READY)
										try {
											grdStatusFlow.emit(GRDVPNHelperStatus.CONNECTING)
											tunnel?.setStateAsync(Tunnel.State.UP)
											grdStatusFlow.emit(GRDVPNHelperStatus.CONNECTED)

										} catch (e: Throwable) {
											val wireGuardError = ErrorMessages[e]
											e.message?.let {
												grdErrorFlow.emit("Failed to connect WireGuard VPN tunnel: $wireGuardError")
											}
											val message = context?.getString(R.string.starting_error, wireGuardError)
											Log.e(TAG, message, e)
										}

									} else {
										grdStatusFlow.emit(GRDVPNHelperStatus.SERVER_ERROR)
									}
								}
							}

							override fun onError(error: String?) {
								GRDConnectManager.getCoroutineScope().launch {
									error?.let { grdErrorFlow.emit("/server-status check failed with error: $it") }
								}
							}
						})
					}
				}

			} else {
				grdErrorFlow.emit("Tunnel name must not be empty!")
			}

		} catch (e: Exception) {
			e.message?.let { grdErrorFlow.emit("Error parsing config! $it") }
		}
	}

    /**
	 * Function that handles the various tasks required to establish a new VPN connection.
	 * Create new VPN credentials on the selected VPN node with a valid Subscriber Credential,
	 * create a new WireGuard configuration with the VPN credentials from the VPN node
     */
    suspend fun configureFirstTimeUserAndConnect(iOnApiResponse: IOnApiResponse) {
        validSubscriberCredential(object : IOnApiResponse {
            override fun onSuccess(any: Any?) {
				val subscriberCredential = any as String

				val serverManager = GRDServerManager()
				serverManager.preferBetaCapableServers = preferBetaCapableServers
				serverManager.vpnServerFeatureEnvironment = vpnServerFeatureEnvironment
				serverManager.regionPrecision = regionPrecision
				serverManager.multihopRegionSet = GRDVPNHelper.multihopEnabled()
				serverManager.selectServerFromRegion(null, object : IOnApiResponse {
					override fun onSuccess(any: Any?) {
						val grdSgwServer = any as GRDSGWServer
						grdSgwServer.hostname?.let {
							Repository.instance.initSGWServer(it)

							val keyPair = KeyPair()
							val keyPairGenerated = KeyPair(keyPair.privateKey)
							//
							// Note from CJ 2026-06-22
							// This is a little nonsensical though
							// it allows for rapid adoption of a new
							// transport protocol in the future
							val transportOptions = mapOf<String, Any>(
								"public-key" to keyPairGenerated.publicKey.toBase64()
							)

							val deviceFilterConfig = GRDDeviceFilterConfigBlocklist().currentBlocklistConfig()?.apiPortableBlocklist()
							val clientRules = getAllClientRules()

							var multihopExitRegionName = GRDRegion.kGRDMultihopExitRegionDisabled
							if (GRDVPNHelper.multihopEnabled() == true) {
								val multihopExitRegion = GRDVPNHelper.preferredMultihopExitRegion()
								if (multihopExitRegion != null) {
									multihopExitRegionName = multihopExitRegion.multihopExitRegionName()
								}
							}

							Repository.instance.createNewVPNDevice(GRD_WIREGUARD, subscriberCredential, transportOptions, deviceFilterConfig, clientRules, multihopExitRegionName, object : IOnApiResponse {
								override fun onSuccess(any: Any?) {
									@Suppress("UNCHECKED_CAST")
									val responseData = any as Map<String, Any>
									val grdCredential = GRDCredential.initGRDCredential(GRDTransportProtocol.GRDTransportProtocolType.GRD_TP_WIREGUARD, validForDays, true, responseData, grdSgwServer, keyPairGenerated)
									GRDCredentialManager().addOrUpdateCredential(grdCredential)

									Repository.instance.getServerStatus(object : IOnApiResponse {
										override fun onSuccess(any: Any?) {
											val preferredDNSServer = getPreferredDNSServers()
											val appExceptionsList = getAppExceptions()
											val smartProxyRoutingEnabled = smartProxyRoutingEnabled()
											val stealthModeEnabled = stealthModeEnabled()
											val configString = GRDWireGuardConfiguration.getWireGuardConfigString(grdCredential, preferredDNSServer, smartProxyRoutingEnabled, appExceptionsList, excludeLANTraffic ?: true, stealthModeEnabled)

											GRDConnectManager.getCoroutineScope().launch {
												connectTunnel(configString, stealthModeEnabled)
											}
											iOnApiResponse.onSuccess(configString)
										}

										override fun onError(error: String?) {
											iOnApiResponse.onError(error)
											GRDConnectManager.getCoroutineScope().launch {
												grdErrorFlow.emit(error.toString())
											}
										}
									})
								}

								override fun onError(error: String?) {
									iOnApiResponse.onError(error)
									GRDConnectManager.getCoroutineScope().launch {
										grdErrorFlow.emit(error.toString())
									}
								}
							})

						} ?: run {
							iOnApiResponse.onError("Failed to select SGW server to connect to")
							GRDConnectManager.getCoroutineScope().launch {
								grdStatusFlow.emit(GRDVPNHelperStatus.SERVER_ERROR)
							}
						}
					}

					override fun onError(error: String?) {
						iOnApiResponse.onError(error)
						error?.let { Log.d(TAG, it) }
					}
				})
            }

            override fun onError(error: String?) {
                iOnApiResponse.onError(error)
            }
        })
    }

	suspend fun configureFirstTimeUserForServerAndConnect(server: GRDSGWServer, iOnApiResponse: IOnApiResponse) {
		validSubscriberCredential(object : IOnApiResponse {
			override fun onSuccess(any: Any?) {
				val subscriberCredential = any as String
				Repository.instance.initSGWServer(server.hostname!!)

				val keyPair = KeyPair()
				val keyPairGenerated = KeyPair(keyPair.privateKey)
				//
				// Note from CJ 2026-06-22
				// This is a little nonsensical though
				// it allows for rapid adoption of a new
				// transport protocol in the future
				val transportOptions = mapOf<String, Any>(
					"public-key" to keyPairGenerated.publicKey.toBase64()
				)

				val deviceFilterConfig = GRDDeviceFilterConfigBlocklist().currentBlocklistConfig()?.apiPortableBlocklist()
				val clientRules = getAllClientRules()

				var multihopExitRegionName = GRDRegion.kGRDMultihopExitRegionDisabled
				if (GRDVPNHelper.multihopEnabled() == true) {
					val multihopExitRegion = GRDVPNHelper.preferredMultihopExitRegion()
					if (multihopExitRegion != null) {
						multihopExitRegionName = multihopExitRegion.multihopExitRegionName()
					}
				}

				Repository.instance.createNewVPNDevice(GRD_WIREGUARD, subscriberCredential, transportOptions, deviceFilterConfig, clientRules, multihopExitRegionName, object : IOnApiResponse {
					override fun onSuccess(any: Any?) {
						@Suppress("UNCHECKED_CAST")
						val responseData = any as Map<String, Any>
						val grdCredential = GRDCredential.initGRDCredential(GRDTransportProtocol.GRDTransportProtocolType.GRD_TP_WIREGUARD, validForDays, true, responseData, server, keyPairGenerated)
						GRDCredentialManager().addOrUpdateCredential(grdCredential)

						Repository.instance.getServerStatus(object : IOnApiResponse {
							override fun onSuccess(any: Any?) {
								val preferredDNSServer = getPreferredDNSServers()
								val appExceptionsList = getAppExceptions()
								val smartProxyRoutingEnabled = smartProxyRoutingEnabled()
								val stealthModeEnabled = stealthModeEnabled()
								val configString = GRDWireGuardConfiguration.getWireGuardConfigString(grdCredential, preferredDNSServer, smartProxyRoutingEnabled, appExceptionsList, excludeLANTraffic ?: true, stealthModeEnabled)

								GRDConnectManager.getCoroutineScope().launch {
									connectTunnel(configString, stealthModeEnabled)
								}
								iOnApiResponse.onSuccess(configString)
							}

							override fun onError(error: String?) {
								iOnApiResponse.onError(error)
								error?.let {
									GRDConnectManager.getCoroutineScope().launch {
										grdErrorFlow.emit(it)
									}
								}
							}
						})
					}

					override fun onError(error: String?) {
						iOnApiResponse.onError(error)
						error?.let {
							GRDConnectManager.getCoroutineScope().launch {
								grdErrorFlow.emit(it)
							}
						}
					}
				})
			}

			override fun onError(error: String?) {
				iOnApiResponse.onError(error)
			}
		})
	}

	/**
	 * Convenience function to reliably obtain a valid Subscriber Credential
	 * by either fetching the cached Subscriber Credential out of the shared preferences
	 * and checking that it is still valid for use within the grace period or
	 * attempts to obtain a new Subscriber Credential from a Connect API environment
	 */
	suspend fun validSubscriberCredential(iOnApiResponse: IOnApiResponse) {
        val subscriberCredential = GRDSubscriberCredential.currentSubscriberCredential()
        if (subscriberCredential != null && !subscriberCredential.isExpired()) {
            iOnApiResponse.onSuccess(subscriberCredential.jwt)
            
        } else {
			var requestBody                 = mutableMapOf<String, Any>()
			val currentPEToken              = GRDPEToken.currentPEToken()
			var validationMethod            = GRDSubscriberCredentialValidationMethod.Invalid
			val preferredValidationMethod   = GRDSubscriberCredential.preferredValidationMethod()

			//
			// Determine if the validation method should be locked
			// to a specific kind of validation, or whether it should
			// run in automatic mode
			if (preferredValidationMethod != GRDSubscriberCredentialValidationMethod.Invalid) {
				validationMethod = preferredValidationMethod

			} else if (preferredValidationMethod == GRDSubscriberCredentialValidationMethod.Custom) {
				validationMethod = GRDSubscriberCredentialValidationMethod.Custom
				if (customSubscriberCredentialAuthKeys != null) {
					requestBody = customSubscriberCredentialAuthKeys as MutableMap<String, Any>
				}

			} else {
				GRDLogger.d(TAG, "Subscriber Credential validation automatic mode")
				//
				// Automatic mode attempting to determine what kind of
				//  subscription the user most likely has
				if (currentPEToken != null) {
					validationMethod = GRDSubscriberCredentialValidationMethod.PEToken

				} else {
					validationMethod = GRDSubscriberCredentialValidationMethod.GooglePlayToken
				}
			}

			if (validationMethod == GRDSubscriberCredentialValidationMethod.PEToken) {
				requestBody["validation-method"] = "pe-token"
				if (currentPEToken == null) {
					grdStatusFlow.emit(GRDVPNHelperStatus.MISSING_PET)
					grdErrorFlow.emit("Subscriber Credential validation method set to PE-Token but no PE-Token is available on device")
					iOnApiResponse.onError("Subscriber Credential validation method set to PE-Token but no PE-Token is available on device")
					return
				}
				requestBody["pe-token"] = currentPEToken.token.toString()

			} else {
				requestBody["validation-method"] = "iap-android"
				val currentPurchase = GRDBillingManager.getCurrentPurchase()
				if (currentPurchase != null) {
					currentPurchase.products.firstOrNull()?.let { requestBody["product-id"] = it }
					requestBody["purchase-token"] = currentPurchase.purchaseToken
					requestBody["bundle-id"] = iapApplicationId ?: context?.packageName ?: ""
					requestBody["product-type"] = if (GRDBillingManager.isSubscription(currentPurchase)) "subscription" else "consumable"

				} else {
					iOnApiResponse.onError("No valid purchase found")
					return
				}
			}

			Repository.instance.getSubscriberCredential(requestBody, object : IOnApiResponse {
				override fun onSuccess(any: Any?) {
					val subCredentialResponse = any as SubscriberCredentialResponse
					subCredentialResponse.subscriberCredential?.let { scs ->
						iOnApiResponse.onSuccess(scs)
					} ?: run {
						iOnApiResponse.onError("Missing subscriberCredential")
						GRDConnectManager.getCoroutineScope().launch {
							grdErrorFlow.emit("Missing subscriberCredential")
						}
					}
				}

				override fun onError(error: String?) {
					error?.let { e ->
						val errorMessage =
							if (e.contains("Failed to query password equivalent token data or password equivalent token does not exist")) {
								Constants.SUBSCRIBER_CREDENTIAL_FAIL_PET
							} else {
								e
							}
						iOnApiResponse.onError(errorMessage)
						GRDConnectManager.getCoroutineScope().launch {
							grdErrorFlow.emit(errorMessage)
						}
					}
				}
			})
        }
    }

	/**
	 * Convenience function removing the Subscriber Credential
	 * from the keystore, the main credential out of GRDCredentialManager
	 * as well as GRDLogger specific logs if any were previously generated
	 */
	fun clearLocalCache() {
		GRDSubscriberCredential.removeCurrent()
		GRDCredentialManager().deleteMainCredential()
		GRDLogger.deleteAllLogs()
    }

    /* Handles VPN credential invalidation on the server and removal locally on the device. */
    suspend fun clearVPNConfiguration() {
        val mainCredentials = GRDCredentialManager().getMainCredentials()
        validSubscriberCredential(object : IOnApiResponse {
            override fun onSuccess(any: Any?) {
                if (!mainCredentials?.clientId.isNullOrEmpty()) {
                    val requestBody = mutableMapOf<String, Any>(
						"subscriber-credential" to any as String,
						"api-auth-token" to mainCredentials.apiAuthToken.toString()
					)
                    
                    Repository.instance.invalidateVPNCredentials(mainCredentials.clientId.toString(), requestBody, object : IOnApiResponse {
                        override fun onSuccess(any: Any?) {
                            GRDConnectManager.getCoroutineScope().launch {
                                grdStatusFlow.emit(GRDVPNHelperStatus.VPN_CREDENTIALS_INVALIDATED)
                            }
                        }

                        override fun onError(error: String?) {
                            GRDConnectManager.getCoroutineScope().launch {
                                grdErrorFlow.emit("Failed to invalidate VPN credentials: $error")
                            }
                        }
                    })
                    
                    //
                    // Regardless of the outcome of the API request
                    // ensure that we clear everything else locally
                    // on the device
					GRDCredentialManager().deleteMainCredential()
                    
                } else {
                    GRDConnectManager.getCoroutineScope().launch {
                        grdErrorFlow.emit("VPN credential 'device-id' missing")
                    }
                }
            }

            override fun onError(error: String?) {
                GRDConnectManager.getCoroutineScope().launch {
                    error?.let { grdErrorFlow.emit(it) }
                }
            }
        })
    }

    /*  Checks whether the a valid GRDCredential object is present on the device and verifies
        properties of the object are not nil or an empty string. This function needs to be called
        in the high level API code paths prior to trying to re-establish a VPN connection to check
        whether all the information is present on device. */
    fun activeConnectionPossible(credential: GRDCredential?): Boolean {
		if (credential != null) {
			return !credential.hostname.isNullOrEmpty() && !credential.apiAuthToken.isNullOrEmpty() && !credential.devicePublicKey.isNullOrEmpty() && !credential.devicePrivateKey.isNullOrEmpty() && !credential.clientId.isNullOrEmpty() && !credential.IPv4Address.isNullOrEmpty()
		}

		return false
    }

    fun setVariables() {
        if (connectAPIHostname.isEmpty()) {
            connectAPIHostname = Constants.kGRDConnectAPIHostname
        }
        if (tunnelName.isEmpty()) {
            GRDConnectManager.getCoroutineScope().launch {
                grdErrorFlow.emit("Tunnel name is empty!")
            }
        }
        if (connectPublishableKey.isEmpty()) {
            GRDConnectManager.getCoroutineScope().launch {
                grdErrorFlow.emit("Connect public key is empty!")
            }
        }
        preferredValidationMethod = GRDSubscriberCredential.preferredValidationMethod()

        Repository.instance.connectPublishableKey = connectPublishableKey
        Repository.instance.initConnectAPIServer()
		Repository.instance.initConnectSubscriberServer(connectAPIHostname)

		val mainCredentials = GRDCredentialManager().getMainCredentials()
		if (mainCredentials != null) {
			Repository.instance.initSGWServer(mainCredentials.hostname.toString())
		}
    }

    private fun handleOkHttpClient() {
        if (Repository.instance.httpClient == Repository.instance.defaultHTTPClient()) {
            Repository.instance.httpClient = null
            Repository.instance.initConnectAPIServer()
            Repository.instance.initConnectSubscriberServer(connectAPIHostname)

            val hostname = GRDCredentialManager().getMainCredentials()?.hostname
            if (!hostname.isNullOrEmpty()) {
                Repository.instance.initSGWServer(hostname)
            }
        }
        Log.d(TAG, "httpClient: ${Repository.instance.httpClient}, " +
                    "Default httpClient: ${Repository.instance.defaultHTTPClient()}, " +
                    "Host name: ${GRDCredentialManager().getMainCredentials()?.hostname}")
    }

	/**
	 * Resets all the values set in GuardianConnect either encrypted into the Keystore or unencrypted in the SharedPreferences
	 */
    fun resetAllGuardianConnectValues() {
        GRDConnectManager.getSharedPrefsEditor().clear().apply()
    }

    enum class GRDVPNHelperStatus() {
        UNKNOWN,
        MISSING_PET,
        ERROR_CONNECTING,
        DISCONNECTED,
        DISCONNECTING,
        CONNECTING,
        CONNECTED,
        VPN_CREDENTIALS_INVALIDATED,
        SERVER_READY,
        SERVER_ERROR,
    }

	val grdStatusFlow           = MutableSharedFlow<GRDVPNHelperStatus>()
	val grdErrorFlow            = MutableSharedFlow<String>()
    val grdVPNPermissionFlow    = MutableSharedFlow<Intent>()
}
