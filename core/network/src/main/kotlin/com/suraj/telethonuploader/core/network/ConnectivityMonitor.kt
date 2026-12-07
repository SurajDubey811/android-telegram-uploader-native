package com.suraj.telethonuploader.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class NetworkState(
    val isConnected: Boolean = false,
    val isUnmeteredWifi: Boolean = false,
    val isMetered: Boolean = false,
    val description: String = "Checking...",
    val isWifi: Boolean = false,
) {
    fun permitsUpload(wifiOnly: Boolean): Boolean {
        if (!isConnected) return false
        return if (wifiOnly) isUnmeteredWifi else true
    }
}

interface ConnectivityObserver {
    val networkState: StateFlow<NetworkState>
    fun currentState(): NetworkState
}

@Singleton
class AndroidConnectivityMonitor @Inject constructor(
    @ApplicationContext context: Context,
) : ConnectivityObserver {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _networkState = MutableStateFlow(readSnapshot())
    override val networkState: StateFlow<NetworkState> = _networkState.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            _networkState.value = readSnapshot()
        }

        override fun onLost(network: Network) {
            _networkState.value = readSnapshot()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            _networkState.value = readSnapshot()
        }
    }

    init {
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, callback)
        }
    }

    override fun currentState(): NetworkState {
        val state = readSnapshot()
        _networkState.value = state
        return state
    }

    private fun readSnapshot(): NetworkState {
        val network = connectivityManager.activeNetwork ?: return NetworkState(
            isConnected = false,
            isUnmeteredWifi = false,
            isMetered = false,
            description = "Offline",
        )
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return NetworkState(
            isConnected = false,
            isUnmeteredWifi = false,
            isMetered = false,
            description = "Offline",
        )
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val desc = when {
            !hasInternet -> "No internet"
            isWifi && isUnmetered -> "Wi-Fi (Unmetered)"
            isWifi -> "Wi-Fi (Metered)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            else -> "Connected"
        }
        return NetworkState(
            isConnected = hasInternet,
            isUnmeteredWifi = hasInternet && isWifi && isUnmetered,
            isMetered = hasInternet && !isUnmetered,
            description = desc,
            isWifi = hasInternet && isWifi,
        )
    }
}
