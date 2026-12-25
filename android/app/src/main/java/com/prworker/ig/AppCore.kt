package com.prworker.ig

import android.content.Context
import com.prworker.ig.api.PrSocialApi
import com.prworker.ig.data.Store
import com.prworker.ig.worker.WorkerEngine
import com.prworker.ig.worker.WorkerService

/**
 * Point d'entree unique partage entre l'activite principale et le service d'arriere-plan.
 * Un seul Store / Api / Engine pour tout le processus : l'activite peut se fermer,
 * le worker continue dans le service foreground.
 */
object AppCore {
    lateinit var store: Store
        private set
    lateinit var api: PrSocialApi
        private set
    lateinit var engine: WorkerEngine
        private set

    @Synchronized
    fun init(context: Context) {
        if (::engine.isInitialized) return
        val appCtx = context.applicationContext
        store = Store(appCtx)
        api = PrSocialApi { store.getToken() }
        engine = WorkerEngine(store, api)
        // Handler d'execution par defaut : service d'arriere-plan (notification + activite/headless).
        // MainActivity le remplace par son handler quand elle est visible.
        engine.onDispatchRequest = { order ->
            WorkerService.dispatchFromBackground(appCtx, order, store)
        }
    }
}
