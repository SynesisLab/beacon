package dev.beacon

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import dev.beacon.core.network.tether.TetherCoordinator
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class BeaconApp : Application() {

    /** B16 tether feed lifecycle (self-starting singleton): injected here so
     *  it lives for the process — connects while signed in + features.tether,
     *  drops on sign-out. Field injection runs before onCreate. */
    @Inject
    lateinit var tetherCoordinator: TetherCoordinator

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
            // Socket.IO client protocol trace → logcat (M4-d3 handshake probe):
            // the client logs via j.u.l, which has NO default handlers here —
            // bridge io.socket.* records to Timber.
            java.util.logging.Logger.getLogger("io.socket").apply {
                level = java.util.logging.Level.FINE
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) {
                        Timber.d("jul[%s] %s", record.loggerName?.substringAfterLast('.') ?: "?", record.message)
                    }
                    override fun flush() {}
                    override fun close() {}
                })
                useParentHandlers = false
            }
        }
    }
}