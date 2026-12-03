package com.aurora.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.aurora.music.viewmodel.PlayerUiState
import com.aurora.music.viewmodel.PlayerViewModel

/**
 * 把 ticker 的高频播放进度合进展示用的 state。
 *
 * [PlayerUiState.positionSec] 现在只在切歌、恢复队列这类低频时刻写入；正在播放的
 * 位置由 [PlayerViewModel.progress] 每 200ms 提供。播放页、进度行读这个函数拿到
 * 合并后的值，其它页面继续用 state，就不会跟着进度整页重组。
 *
 * 只在“本机播放”的界面调用：投屏接收的位置来自接收端自己的 state。
 */
@Composable
fun PlayerUiState.withLiveProgress(): PlayerUiState {
    val vm: PlayerViewModel = viewModel()
    val live by vm.progress.collectAsStateWithLifecycle()
    return copy(
        positionSec = live.positionSec,
        isBuffering = live.isBuffering,
    )
}
