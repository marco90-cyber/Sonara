package com.marco.mlplayer.audio

/**
 * Annulla/Ripeti e confronto A/B dell'equalizzatore. Tiene solo valori: chi la usa applica l'equalizzatore restituito.
 * I due lati del confronto hanno ognuno la propria storia. Il volume digitale non fa parte delle modifiche:
 * si cambia anche coi tasti del telefono e non deve mai saltare da solo.
 */
class EqHistory(private val now: () -> Long = System::currentTimeMillis) {
    private class Stack {
        val undo = ArrayDeque<DspSettings>()
        val redo = ArrayDeque<DspSettings>()
    }

    private var stacks = arrayOf(Stack(), Stack())
    private var lastEdit = 0L

    /** Lato che suona: 0 = A, 1 = B. */
    var side = 0; private set
    /** L'altro lato del confronto; null se il confronto è chiuso. */
    var other: DspSettings? = null; private set
    val comparing: Boolean get() = other != null

    private val stack get() = stacks[side]
    val canUndo: Boolean get() = stack.undo.isNotEmpty()
    val canRedo: Boolean get() = stack.redo.isNotEmpty()

    /** Registra una modifica. Quelle ravvicinate (un cursore trascinato) contano come una sola. */
    fun record(before: DspSettings, after: DspSettings) {
        if (after.copy(dvcDb = before.dvcDb) == before) return
        val t = now()
        val s = stack
        if (s.undo.isEmpty() || t - lastEdit > MERGE_MS) {
            s.undo.addLast(before)
            if (s.undo.size > MAX) s.undo.removeFirst()
        }
        s.redo.clear()
        lastEdit = t
    }

    fun undo(current: DspSettings): DspSettings? = step(current, stack.undo, stack.redo)

    fun redo(current: DspSettings): DspSettings? = step(current, stack.redo, stack.undo)

    private fun step(current: DspSettings, from: ArrayDeque<DspSettings>, to: ArrayDeque<DspSettings>): DspSettings? {
        val v = from.removeLastOrNull() ?: return null
        to.addLast(current)
        lastEdit = 0L
        return v.copy(dvcDb = current.dvcDb)
    }

    /** Apre il confronto: B parte uguale ad A. */
    fun startCompare(current: DspSettings) {
        if (comparing) return
        stacks[1] = Stack()
        side = 0
        other = current
        lastEdit = 0L
    }

    /** Passa all'altro lato e restituisce il suo equalizzatore. */
    fun flip(current: DspSettings): DspSettings? {
        val v = other ?: return null
        other = current
        side = 1 - side
        lastEdit = 0L
        return v.copy(dvcDb = current.dvcDb)
    }

    /** Chiude il confronto tenendo il lato che suona, con la sua storia. */
    fun stopCompare() {
        if (!comparing) return
        stacks = arrayOf(stack, Stack())
        side = 0
        other = null
        lastEdit = 0L
    }

    /** Si è passati all'equalizzatore di un altro dispositivo: la storia non vale più. */
    fun clear() {
        stacks = arrayOf(Stack(), Stack())
        side = 0
        other = null
        lastEdit = 0L
    }

    private companion object {
        const val MERGE_MS = 700L
        const val MAX = 50
    }
}
