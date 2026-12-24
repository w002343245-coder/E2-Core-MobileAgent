// GPT-6.3 ASTRA [E2-V2-TEST]
// Module: Settings UI
// Purpose: Check actual Compose button bounds and dialog scrolling on compact displays.
// Change: Added
package com.agent.lite

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config
import java.time.Duration

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], qualifiers="w320dp-h560dp-mdpi")
class SettingsLayoutTest {
    private fun all(node:SemanticsNode):List<SemanticsNode> = listOf(node)+node.children.flatMap { all(it) }
    private fun layout(zh:Boolean,scale:Float,panel:Int=0) {
        val host=Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity=host.get()
            ModelsV2.init(activity)
            lateinit var root:RootForTest
            lateinit var popup:RootForTest
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f,scale)) {
                    MaterialTheme {
                        root=LocalView.current as RootForTest
                        Box(Modifier.width(if(panel==0) 260.dp else 300.dp)) { V2Settings(zh) }
                        SettingsDialogV2(if(zh) "自动化" else "Automation",zh,{}) {
                            popup=LocalView.current as RootForTest
                            when(panel) {
                                0 -> AutomationV2(zh)
                                1 -> ModelSettingsV2(zh)
                                2 -> WebSettingsV2(zh)
                                else -> SkillSettingsV2(zh)
                            }
                        }
                    }
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            val buttons=all(root.semanticsOwner.rootSemanticsNode).filter { SemanticsActions.OnClick in it.config }
            check(buttons.size==4)
            val width=if(panel==0) 260 else 146
            check(buttons.all { it.size.width==width && it.size.height>=48 }) { buttons.map { it.size }.toString() }
            val controls=all(popup.semanticsOwner.rootSemanticsNode)
            val scroll=controls.first { SemanticsProperties.VerticalScrollAxisRange in it.config }
            if(panel==0) check(scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()>0)
            val actions=controls.filter { SemanticsActions.OnClick in it.config && SemanticsProperties.EditableText !in it.config }
            check(actions.size>=if(panel==0) 4 else 2)
            check(actions.all { it.size.width>=48 && it.size.height>=48 }) { actions.map { it.size }.toString() }
        } finally { host.pause().stop().destroy() }
    }
    @Test fun modelGrid() = layout(true,1f,1)
    @Test fun webGrid() = layout(false,1f,2)
    @Test fun skillGrid() = layout(true,1f,3)
    @Test fun compactChinese() = layout(true,1f)
    @Test fun largeEnglish() = layout(false,1.4f)
}
