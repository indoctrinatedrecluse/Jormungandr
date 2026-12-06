package org.jormungandr.core.plot

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Application-wide service coordinating graphical plots across Jupyter, Matplotlib,
 * Seaborn, and DataFrame Studio.
 */
@Service(Service.Level.APP)
class PlotManagerService {

    private val _plots = MutableStateFlow<List<PlotItem>>(emptyList())
    val plots: StateFlow<List<PlotItem>> = _plots.asStateFlow()

    private val _activePlot = MutableStateFlow<PlotItem?>(null)
    val activePlot: StateFlow<PlotItem?> = _activePlot.asStateFlow()

    private val _webPlots = MutableStateFlow<List<WebPlotItem>>(emptyList())
    val webPlots: StateFlow<List<WebPlotItem>> = _webPlots.asStateFlow()

    private val _activeWebPlot = MutableStateFlow<WebPlotItem?>(null)
    val activeWebPlot: StateFlow<WebPlotItem?> = _activeWebPlot.asStateFlow()

    companion object {
        private const val MAX_CACHED_PLOTS = 50
        @Volatile
        private var testFallback: PlotManagerService? = null

        fun getInstance(): PlotManagerService {
            return ApplicationManager.getApplication()?.getService(PlotManagerService::class.java)
                ?: (testFallback ?: PlotManagerService().also { testFallback = it })
        }
    }

    fun addPlot(plot: PlotItem) {
        val evicted = mutableListOf<PlotItem>()
        _plots.update { existing ->
            val next = (existing + plot).toMutableList()
            while (next.size > MAX_CACHED_PLOTS) {
                evicted.add(next.removeAt(0))
            }
            next
        }
        evicted.forEach { runCatching { it.image.flush() } }
        _activePlot.value = plot
    }

    fun selectPlot(plot: PlotItem) {
        _activePlot.value = plot
    }

    fun removePlot(id: String) {
        val removed = mutableListOf<PlotItem>()
        _plots.update { existing ->
            existing.filter { p ->
                val keep = p.id != id
                if (!keep) removed.add(p)
                keep
            }
        }
        removed.forEach { runCatching { it.image.flush() } }
        if (_activePlot.value?.id == id) {
            _activePlot.value = _plots.value.lastOrNull()
        }
    }

    fun addWebPlot(plot: WebPlotItem) {
        _webPlots.update { existing ->
            val next = (existing + plot).toMutableList()
            while (next.size > MAX_CACHED_PLOTS) next.removeAt(0)
            next
        }
        _activeWebPlot.value = plot
    }

    fun selectWebPlot(plot: WebPlotItem) {
        _activeWebPlot.value = plot
    }

    fun removeWebPlot(id: String) {
        _webPlots.update { existing -> existing.filter { it.id != id } }
        if (_activeWebPlot.value?.id == id) {
            _activeWebPlot.value = _webPlots.value.lastOrNull()
        }
    }

    fun clearAllWebPlots() {
        _webPlots.value = emptyList()
        _activeWebPlot.value = null
    }

    fun clearAll() {
        val oldPlots = _plots.value
        _plots.value = emptyList()
        oldPlots.forEach { runCatching { it.image.flush() } }
        _activePlot.value = null
        _webPlots.value = emptyList()
        _activeWebPlot.value = null
    }
}
