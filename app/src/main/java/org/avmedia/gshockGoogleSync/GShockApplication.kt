package org.avmedia.gshockGoogleSync

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.avmedia.gshockGoogleSync.di.GShockRepository
import org.avmedia.gshockGoogleSync.pairing.CompanionDeviceCoordinator
import org.avmedia.gshockGoogleSync.receivers.BluetoothStateReceiver
import org.avmedia.gshockGoogleSync.services.DeviceManager
import org.avmedia.gshockGoogleSync.ui.actions.ActionRunner
import org.avmedia.gshockGoogleSync.utils.ActivityProvider
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class GShockApplication : Application() {
    private lateinit var eventHandler: MainEventHandler

    @Inject
    lateinit var autoWatchFace: org.avmedia.gshockGoogleSync.session.AutoWatchFace

    @Inject
    lateinit var deviceManager: DeviceManager

    @Inject
    lateinit var repository: GShockRepository

    @Inject
    lateinit var companionDeviceCoordinator: CompanionDeviceCoordinator

    @Inject
    lateinit var actionRunner: ActionRunner

    @Inject
    lateinit var sessionManager: org.avmedia.gshockGoogleSync.session.SessionManager

    @Inject
    lateinit var sessionEventBridge: org.avmedia.gshockGoogleSync.session.SessionEventBridge

    @Inject
    lateinit var pluginHub: org.avmedia.gshockGoogleSync.plugins.PluginHub

    fun init() {
        Timber.i("Initializing GShockApplication")
        CoroutineScope(Dispatchers.IO).launch {
            companionDeviceCoordinator.init()
        }
    }

    @SuppressLint("NewApi")
    override fun onCreate() {
        super.onCreate()
        // The removed HTTP calls feature: drop what it stored, once and quietly.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                org.avmedia.gshockGoogleSync.utils.LocalDataStorage.deleteMatching(
                    applicationContext, org.avmedia.gshockGoogleSync.utils.RemovedFeatureCleanup::isRemoved,
                )
            }.onFailure { Timber.w(it, "Cleanup of removed settings failed") }
        }
        // Every line goes through Timber to logcat; the App log screen reads the app's own logcat.
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
            Timber.d("Timber planted for Debug")
        } else {
            Timber.plant(org.avmedia.gshockGoogleSync.log.InfoLogTree())
        }

        // The App log is the only log: the transfer exports of earlier versions are removed.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { org.avmedia.gshockGoogleSync.ui.health.HealthLogShare.dropOldExports(applicationContext) }
                .onFailure { Timber.w(it, "Removing the old transfer exports failed") }
        }
        // Workouts: a workout is marked fetched on the watch only after it is stored.
        org.avmedia.gshockapi.io.H5600WorkoutIO.sink =
            { org.avmedia.gshockGoogleSync.h5600.history.WorkoutStore.save(applicationContext, it) }
        // The App log: the app's lines and the library's (its log hook) in one rolling file.
        org.avmedia.gshockGoogleSync.log.AppLog.install()
        org.avmedia.gshockGoogleSync.h5600.H5600Session.onStored =
            { org.avmedia.gshockGoogleSync.h5600.history.HistoryStore.record(applicationContext, it) }
        org.avmedia.gshockGoogleSync.h5600.H5600Session.dayMerger =
            { org.avmedia.gshockGoogleSync.h5600.history.HistoryStore.mergeDay(applicationContext, it) }
        // A build made without the H5600 health functions (-Ph5600.health.enabled=false) sets this off. Before anything asks.
        org.avmedia.gshockGoogleSync.watch.WatchInfoH5600Features.healthEnabled = org.avmedia.gshockGoogleSync.BuildConfig.H5600_HEALTH_ENABLED
        autoWatchFace.start()
        // The history database lives in the H5600 module; it asks the app which watch is current.
        org.avmedia.gshockGoogleSync.h5600.history.HistoryDb.watches = org.avmedia.gshockGoogleSync.watch.AppHistoryWatches
        org.avmedia.gshockGoogleSync.h5600.H5600Logging.log = org.avmedia.gshockGoogleSync.log.AppH5600Log
        // A setting written from a screen: the raw cache of the plugins must not keep the old value.
        org.avmedia.gshockGoogleSync.ui.watchhealth.WatchSettingsAccess.onWritten = { org.avmedia.gshockGoogleSync.watchvalues.RawSettings.shared.forget(it) }
        // A LifeLog transfer of an earlier connection must not store or release anything in a later one.
        org.avmedia.gshockGoogleSync.session.H5600ConnectionGuard.install(CoroutineScope(Dispatchers.Default), sessionManager)
        ActivityProvider.initialize(this)
        ContextCompat.registerReceiver(
            this,
            BluetoothStateReceiver(),
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        // The plugins (Home Assistant, ...) start before the session wiring, so they hear the first connection.
        pluginHub.start()
        eventHandler = MainEventHandler(
            context = this,
            repository = repository,
            sessionManager = sessionManager,
            pluginHub = pluginHub,
        )
        eventHandler.setupEventSubscription()
        actionRunner.setupActionSubscriptions()
        sessionEventBridge.setupEventBridge()
        // The same start with or without a screen (a reboot, a killed app: the companion device service starts us).
        org.avmedia.gshockGoogleSync.log.AppLog.log(
            org.avmedia.gshockGoogleSync.log.LogSource.App,
            "App start: session events, plugins, and the watch coordinator ready",
        )
    }

    override fun onTerminate() {
        super.onTerminate()
    }
}