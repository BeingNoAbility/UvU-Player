# UvU-Player TODO（v1.4.0 候选）

本文档记录经评估有意暂缓、计划在 `v1.4.0` 及后续版本按实机反馈推进的优化项。

## 播放内核与路由

- [ ] **基于实机 `UvUDiag` 遥测的窄范围 10-bit Profile 路由评估**
  - 仅在收到老旧 TV/盒子播放 HEVC Main10 / VP9 Profile 2 出现 `videoIsHw = false` 软解卡顿的实机反馈后，按需评估窄范围 Profile 级硬解探测。
  - **架构红线**：禁止基于 `MediaCodecInfo.VideoCapabilities.areSizeAndRateSupported(w, h, fps)` 做播前分辨率/帧率拦截，避免 TV HAL 保守漏报将本可零拷贝硬解的 4K HDR10/HLG 误踢给兼容内核软解。
- [ ] **播中手动切轨失败自动回退上一正常音轨**
  - 播放过程中用户手动切换到损坏或不兼容的音轨并触发音频错误时，探索在不冷切播放内核（不中断画面、不丢 HDR 与外挂字幕状态）的前提下自动回退至上一条正常音轨并弹提示。
