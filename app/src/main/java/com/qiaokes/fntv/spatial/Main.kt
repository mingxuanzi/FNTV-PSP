package com.qiaokes.fntv.spatial

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.qiaokes.fntv.spatial.ui.player.PLAYER_STAGE_ID
import com.qiaokes.fntv.spatial.ui.player.PlayerStageScreen

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultWindowContainer {
            PicoTheme {
                MainWindow { minWidth, minHeight ->
                    Modifier.windowConstraints(
                        minWidth = minWidth,
                        minHeight = minHeight,
                        maxWidth = Dp.Infinity,
                        maxHeight = Dp.Infinity,
                    )
                }
            }
        }

        Stage(
            id = PLAYER_STAGE_ID,
            immersion = Immersion(100, 100, 100),
        ) {
            PicoTheme {
                PlayerStageScreen()
            }
        }
    }
