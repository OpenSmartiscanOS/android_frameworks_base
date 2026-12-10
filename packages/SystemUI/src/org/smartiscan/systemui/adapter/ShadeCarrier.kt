package org.smartiscan.systemui.adapter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The carrier names of the shade status row (A11 NotificationPanelStatusBar NetworkNameGroup: one NetworkInfo per
 * SIM, network operator name, divider between). Read on the worker with public telephony APIs (SystemUI holds
 * READ_PHONE_STATE); the row only reads [ShadeCarrierCache]. Started and stopped with the switch (StyleRuntime).
 */
class ShadeCarrier(
    private val context: Context,
    private val worker: Executor,
    private val main: Executor,
) {
    private val generation = AtomicLong()
    private var registered = false // worker only
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { refresh() }
    }

    /** Worker. */
    fun start() {
        if (registered) return
        registered = true
        context.registerReceiver(receiver, IntentFilter().apply {
            addAction(TelephonyManager.ACTION_SERVICE_PROVIDERS_UPDATED)
            addAction(SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction("android.intent.action.SIM_STATE_CHANGED")
        }, Context.RECEIVER_EXPORTED)
        refresh()
    }

    /** Worker. */
    fun stop() {
        generation.incrementAndGet()
        if (!registered) return
        registered = false
        try { context.unregisterReceiver(receiver) } catch (e: IllegalArgumentException) { }
        main.execute { ShadeCarrierCache.mutable.value = emptyList() }
    }

    fun refresh() {
        val ticket = generation.incrementAndGet()
        worker.execute {
            val names = try { read() } catch (e: SecurityException) { emptyList() }
            main.execute { if (ticket == generation.get()) ShadeCarrierCache.mutable.value = names }
        }
    }

    private fun read(): List<String> {
        val subs = context.getSystemService(SubscriptionManager::class.java)
            ?.activeSubscriptionInfoList.orEmpty().sortedBy { it.simSlotIndex }
        val telephony = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        return subs.mapNotNull { info ->
            val network = telephony.createForSubscriptionId(info.subscriptionId).networkOperatorName
            (network.takeIf { !it.isNullOrBlank() } ?: info.carrierName?.toString())?.takeIf { it.isNotBlank() }
        }
    }
}

object ShadeCarrierCache {
    internal val mutable = MutableStateFlow<List<String>>(emptyList())
    val state = mutable.asStateFlow()
}
