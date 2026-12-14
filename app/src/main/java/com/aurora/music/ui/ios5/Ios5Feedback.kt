package com.aurora.music.ui.ios5

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Momentary darkening for keys and covers. Table cells supply their own selection fill. */
internal object Ios5PressIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = PressNode(interactionSource)
    override fun hashCode() = javaClass.hashCode()
    override fun equals(other: Any?) = other === this
}

private class PressNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
    private val shade = Animatable(0f)
    private var focused by mutableStateOf(false)

    override fun onAttach() {
        coroutineScope.launch {
            var fade: Job? = null
            shade.snapTo(0f)
            focused = false
            source.interactions.collect { event ->
                when (event) {
                    is PressInteraction.Press -> {
                        fade?.cancel()
                        shade.snapTo(0.24f)
                    }
                    is PressInteraction.Release, is PressInteraction.Cancel -> {
                        fade = launch { shade.animateTo(0f, tween(150)) }
                    }
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (shade.value > 0f) drawRect(Color.Black.copy(alpha = shade.value))
        if (focused) drawRect(Ios5Colors.IosBlueBright.copy(alpha = 0.25f))
    }
}
