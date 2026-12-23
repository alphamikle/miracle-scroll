package app.miraclescroll.importflow

/**
 * Evaluate independent pairs on a bounded number of workers. Only the caller
 * may touch the graph, report progress, or query the platform's task state.
 */
internal expect fun compareInParallel(count: Int, work: (Int) -> Unit)
