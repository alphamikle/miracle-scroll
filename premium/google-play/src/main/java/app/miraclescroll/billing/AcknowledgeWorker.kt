package app.miraclescroll.billing

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

internal class AcknowledgeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  companion object {
    private const val KEY = "purchaseKey"

    fun schedule(context: Context, key: String) {
      val work = OneTimeWorkRequestBuilder<AcknowledgeWorker>()
        .setInputData(workDataOf(KEY to key))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .build()
      WorkManager.getInstance(context).enqueueUniqueWork("play-ack-$key", ExistingWorkPolicy.KEEP, work)
    }
  }

  override suspend fun doWork(): Result {
    val key = inputData.getString(KEY) ?: return Result.failure()
    val outcome = try {
      withTimeoutOrNull(90_000L) {
        withContext(Dispatchers.Main) { PremiumProvider.billing.acknowledge(key) }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      return Result.retry()
    }
    return when (outcome) {
      Acknowledgement.DONE -> Result.success()
      Acknowledgement.FAILED -> Result.failure()
      Acknowledgement.RETRY, null -> Result.retry()
    }
  }
}
