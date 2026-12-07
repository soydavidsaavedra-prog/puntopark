package com.estacionamiento.app.data.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.estacionamiento.app.EstacionamientoApp
import com.estacionamiento.domain.sync.SyncReport
import java.util.concurrent.TimeUnit

/**
 * Envía la cola con la app cerrada. Android lo ejecuta cada 15 minutos como mínimo y
 * solo con red; tras un fallo pasajero reintenta con su propia espera exponencial.
 * Lo que se envía y cómo se marca es lo mismo que con la app abierta.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val controller = (applicationContext as EstacionamientoApp).container.syncController
        val report = controller.runBackgroundPass() ?: return Result.success()
        return if (report.outcome == SyncReport.Outcome.RETRY_LATER) Result.retry() else Result.success()
    }
}

/** Programa [SyncWorker] mientras el envío esté activado. */
class WorkManagerBackgroundSync(private val context: Context) : BackgroundSync {
    override fun schedule() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request())
    }

    override fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    companion object {
        const val WORK_NAME = "envio-cola"

        fun request(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<SyncWorker>(PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
    }
}
