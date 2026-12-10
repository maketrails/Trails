@file:OptIn(ExperimentalCoroutinesApi::class)

package es.jvbabi.trails.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.app.NotificationCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import co.touchlab.kermit.Logger
import es.jvbabi.trails.domain.repository.*
import es.jvbabi.trails.shared.compose.R
import es.jvbabi.trails.utils.backgroundExceptionHandler
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class AndroidLocationService: Service(), LocationListenerCompat, KoinComponent {

    private val serviceScope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + backgroundExceptionHandler("AndroidLocationService")
    )

    private val locationRepository by inject<LocationRepository>()
    private val snapshotRepository by inject<SnapshotRepository>()
    private val devicesRepository by inject<DevicesRepository>()
    private val keyValueRepository by inject<KeyValueRepository>()
    private val trailsServerRepository by inject<TrailsServerRepository>()

    companion object {
        private const val NOTIFICATION_ID = 1

        /** Update interval, in the foreground and the background alike. */
        private const val INTERVAL_MILLIS = 10_000L

        /** Fixes less accurate than this are dropped while accurate ones keep coming. */
        private const val MAX_ACCURACY_METERS = 50f

        /**
         * Once no accurate fix has been accepted for this long, an inaccurate one is taken
         * anyway, so a device without a GPS view (indoors, underground) doesn't freeze in place.
         */
        private const val ACCURATE_FIX_TIMEOUT_MILLIS = 5 * 60_000L

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }

    private lateinit var locationManager: LocationManager

    /** Elapsed realtime (ms since boot) of the last fix that was stored, or null before the first one. */
    private var lastStoredFixElapsedRealtimeMillis: Long? = null

    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        val notification = createNotification()
        foregroundStarted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            // From Android 12 on, a location foreground service must not be started from the
            // background -> ForegroundServiceStartNotAllowedException. Shut down cleanly instead
            // of letting the app crash.
            Log.w("LocationService", "startForeground not allowed, stopping the service: $e")
            false
        }
        if (!foregroundStarted) stopSelf()
    }

    private var isStarted = false

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            stopSelf()
            return START_NOT_STICKY
        }
        // No wake lock here: the LocationManager wakes the device to deliver each fix, and a
        // wake lock held for the whole lifetime of the service kept the CPU from ever sleeping.
        if (!isStarted) {
            isStarted = true
            serviceScope.launch {
                combine(
                    keyValueRepository.get(Key.Host),
                    keyValueRepository.get(Key.ShowHomeserverInPersistentNotification)
                        .map { it ?: Key.ShowHomeserverInPersistentNotification.defaultValue },
                ) { homeserver, showHomeserver -> homeserver.takeIf { showHomeserver } }
                    .distinctUntilChanged()
                    .collect { homeserver ->
                        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        manager.notify(NOTIFICATION_ID, createNotification(homeserver))
                    }
            }
            serviceScope.launch {
                keyValueRepository
                    .get(Key.ThisDeviceId)
                    .filterNotNull()
                    .flatMapLatest { id -> devicesRepository.getDeviceById(id) }
                    .filterNotNull()
                    .distinctUntilChangedBy {}
                    .collect {
                        trailsServerRepository.connectWithHomeserver().await()
                    }
            }
            serviceScope.launch {
                withContext(Dispatchers.Main) {
                    startTracking()
                }
            }
        }
        return START_STICKY
    }

    @RequiresPermission(anyOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    private fun startTracking() {
        _isRunning.value = true
        snapshotRepository.startSnapshotCollection(serviceScope)
        serviceScope.launch {
            keyValueRepository.get(Key.MinimumMovementDistanceToNextSnapshot)
                .map { it ?: Key.MinimumMovementDistanceToNextSnapshot.defaultValue }
                .distinctUntilChanged()
                .collect { minimumDistance ->
                    withContext(Dispatchers.Main) {
                        requestLocationUpdates(minimumDistance)
                    }
                }
        }
    }

    /**
     * (Re-)registers this service for location updates. A new request replaces the previous one.
     *
     * Fixes are requested with high accuracy in the background too: the recorded trail is looked
     * at afterwards and has to be precise, and coarse Wi-Fi/cell positions made it jump around.
     *
     * The minimum movement distance is handed to the provider instead of being applied only after
     * the fact, so a device lying still gets no updates at all and the platform can save power
     * accordingly.
     */
    @SuppressLint("MissingPermission")
    private fun requestLocationUpdates(minimumDistanceInMeters: Int) {
        val request = LocationRequestCompat.Builder(INTERVAL_MILLIS)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateDistanceMeters(minimumDistanceInMeters.toFloat())
            .build()

        // The fused provider (Android 12+) combines GPS with sensors and keeps delivering while
        // the GPS chip has no view of the sky. Older devices stay on GPS.
        val provider =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in locationManager.allProviders) {
                LocationManager.FUSED_PROVIDER
            } else LocationManager.GPS_PROVIDER

        try {
            LocationManagerCompat.requestLocationUpdates(locationManager, provider, request, this, mainLooper)
            Logger.d { "Requesting location updates from $provider (min distance: $minimumDistanceInMeters m)" }
        } catch (unlikely: SecurityException) {
            Log.e("LocationService", "Missing permission: $unlikely")
        }
    }

    /**
     * Whether [location] is accurate enough to be stored. Inaccurate fixes are dropped, unless no
     * fix has been stored for [ACCURATE_FIX_TIMEOUT_MILLIS] — a rough position then still beats
     * a stale one.
     */
    private fun shouldStore(location: Location): Boolean {
        if (location.hasAccuracy() && location.accuracy <= MAX_ACCURACY_METERS) return true
        val lastStored = lastStoredFixElapsedRealtimeMillis ?: return true
        return location.elapsedRealtimeMillisCompat() - lastStored >= ACCURATE_FIX_TIMEOUT_MILLIS
    }

    private fun Location.elapsedRealtimeMillisCompat(): Long = elapsedRealtimeNanos / 1_000_000

    override fun onLocationChanged(location: Location) {
        if (!shouldStore(location)) {
            Logger.d { "Dropping inaccurate location (accuracy: ${location.accuracy} m, provider: ${location.provider})" }
            return
        }
        lastStoredFixElapsedRealtimeMillis = location.elapsedRealtimeMillisCompat()
        serviceScope.launch {
            locationRepository.storeLocation(
                latitude = location.latitude,
                longitude = location.longitude,
                bearing = location.bearing,
                bearingAccuracy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) location.bearingAccuracyDegrees else null,
                locationAccuracy = location.accuracy,
            )
        }
        Logger.d { "Native Location: ${location.latitude}, ${location.longitude} (Provider: ${location.provider})" }
    }

    override fun onProviderEnabled(provider: String) { Log.d("LocationService", "$provider enabled") }
    override fun onProviderDisabled(provider: String) { Log.d("LocationService", "$provider disabled") }

    /**
     * Builds the persistent tracking notification.
     *
     * @param homeserver the home server domain to name in the notification, or `null` to keep it
     * generic — either because it is not known yet or because the user chose to hide it.
     */
    private fun createNotification(homeserver: String? = null): Notification {
        val channelId = "pure_location_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.notification_channel_tracking_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java) as NotificationManager
            manager.createNotificationChannel(channel)
        }

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notification_tracking_title))
            .setContentText(
                if (homeserver != null) getString(R.string.notification_tracking_body_with_homeserver, homeserver)
                else getString(R.string.notification_tracking_body)
            )
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    @RequiresPermission(anyOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        LocationManagerCompat.removeUpdates(locationManager, this)
        _isRunning.value = false
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
