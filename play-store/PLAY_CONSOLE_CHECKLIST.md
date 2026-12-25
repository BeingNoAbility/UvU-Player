# UvU Player — Google Play 上架与维护操作手册

本仓库主分支 `main` 通过 `play` Product Flavor 原生承载 **Google Play 免费纯净版**（包名：`io.github.beingnoability.uvuplayer`，与 GitHub Releases 完整版/纯净版 `io.github.beingnoability.uvuplayer.github` 物理共存、共享同一套核心源码与 CI，无需双仓同步）。

---

## 一、构建 Google Play 正式 `.aab`（Android App Bundle）

Google Play 要求使用你的 **Upload Keystore** 签名 `.aab`（首次上传后由 Google Play App Signing 托管最终分发密钥），并传入 `-Puvu.playBundle=true`（关闭 APK 级 `splits.abi`、启用双 ARM AAB 与原生崩溃符号表）：

```bash
./gradlew --no-daemon :androidApp:bundlePlayRelease \
  -Puvu.playBundle=true \
  -Puvu.storeFile=/path/to/uvu-play-upload.jks \
  -Puvu.storePassword='...' \
  -Puvu.keyAlias='uvu-play-upload' \
  -Puvu.keyPassword='...'
```

产物路径：
`androidApp/build/outputs/bundle/playRelease/androidApp-play-release.aab`
（已内置 `arm64-v8a` + `armeabi-v7a` 16 KB 对齐原生库、`SYMBOL_TABLE` 崩溃符号表、完整 `en`/`zh` 双语资源包，且通过 `androidApp/src/play/AndroidManifest.xml` 彻底剔除 `READ_MEDIA_VIDEO` / `READ_MEDIA_IMAGES`。）

> **GitHub Actions 自动构建 Play `.aab`**：在仓库 Secrets 中配置 `PLAY_UPLOAD_KEYSTORE_BASE64`、`PLAY_UPLOAD_KEYSTORE_PASSWORD`、`PLAY_UPLOAD_KEY_ALIAS`、`PLAY_UPLOAD_KEY_PASSWORD` 后，推送 `play-v*` 标签或手动运行 `.github/workflows/play-release.yml` 即可自动产出正式签名 `.aab`。

---

## 二、Play Console 首次建应用逐项填写指南

### 1. 创建应用
- **应用名称**：`UvU Player`
- **默认语言**：`English (United States)`（再添加 `中文（简体）` 翻译，文案见 `play-store/STORE_LISTING.md`）
- **应用或游戏**：应用（App）
- **免费或付费**：**免费（Free）**（*注意：发布后不可改为付费下载*）
- **类别**：`Video Players & Editors`（视频播放和编辑）

### 2. 隐私政策 URL（Privacy Policy）
本仓库已配置 GitHub Pages 自动部署（`.github/workflows/pages.yml`），公开隐私政策地址为：
`https://beingnoability.github.io/UvU-Player/privacy-policy.html`
（包名：`io.github.beingnoability.uvuplayer`，可与 GitHub Releases 版 `io.github.beingnoability.uvuplayer.github` 同机共存。）

### 3. 账号「交易者（Trader）」声明
- 因本应用 **完全免费、无广告、无应用内购**，个人开发者可合法声明为 **非交易者（Non-Trader）**，**不会**向全球公开个人家庭住址与手机号。

### 4. 应用内容（App Content）逐项答案
| 问卷项 | 推荐填写 |
|---|---|
| **应用访问权限（App access）** | 全部功能无需特殊访问权限即可使用（All functionality is available without special access） |
| **广告（Ads）** | **否**，我的应用不含广告（No, my app does not contain ads） |
| **内容分级（Content rating / IARC）** | 类别选 **Utility / Productivity / Communication / Other**；暴力/色情/粗口/赌博/用户生成内容共享/位置共享/购买等全部选 **否**（获评 Everyone / PEGI 3 / 3+） |
| **目标受众（Target audience）** | 勾选 **13–15、16–17、18 岁及以上**（切勿勾选 13 岁以下儿童，避免触发家庭政策严审） |
| **新闻应用（News apps）** | 否 |
| **COVID-19 / 政府应用 / 金融功能 / 健康** | 全部选 **否 / 不包含** |
| **数据安全（Data safety）** | 你的应用是否收集或分享任何必需的用户数据类型？选 **否（No）**（本地播放记录、设置与本地 Keystore 加密凭据不离机、不上传开发者服务器；用户直连自己的 SMB/WebDAV 属于用户发起的点对点网络访问） |
| **照片和视频权限声明** | **不会触发**（`play` flavor 已通过 `tools:node="remove"` 彻底移除 `READ_MEDIA_VIDEO` 与 `READ_MEDIA_IMAGES`，仅保留 `READ_EXTERNAL_STORAGE maxSdkVersion="32"`） |

### 5. 开启手机 / 平板 + Android TV 分发
1. 左侧菜单 **发布 → 设置 → 高级设置 → 设备类型（Form factors）** → 添加 **Android TV**；
2. 进入 **商店发布 → 主要商店商品详情**（配套图标、置顶图、TV 横幅与 13 张无版权实机截图已离线归档在工作区 `play-release-output/store-assets/`，不入 Git 避免主仓体积膨胀）：
   - 上传应用图标：`app-icon-512x512.png`（512×512）
   - 上传置顶大图：`feature-graphic-1024x500.png`（1024×500）
   - 上传 **手机截图**（5 张，`screenshots/phone/01..05`，24-bit RGB、≤2:1 比例）
   - 上传 **7 英寸 / 10 英寸平板截图**（4 张，`screenshots/tablet/01..04`，横向 16:10 大屏布局）
   - 上传 **Android TV 横幅**：`tv-banner-1280x720.png`（1280×720）
   - 上传 **Android TV 截图**（4 张，`screenshots/tv/01..04`，1920×1080 10-Foot 实机截图）
3. **Android TV 专项检查确认项**：
   - `tv_banner.png` 已补齐全密度（`mdpi` 160×90 至 `xxxhdpi` 640×360，24-bit RGB 无透明通道，且内置 `UvU PURE MEDIA PLAYER` 标识）
   - Manifest 已声明 `LEANBACK_LAUNCHER`、`leanback required=false`、`touchscreen required=false`，零竖屏锁死，支持分屏多窗口
   - 全站控件均可通过标准遥控器方向键 + 确认/返回键到达

---

## 三、新个人号「12 人 × 14 天封闭测试」避坑流程

1. 将 `.aab` 上传至 **测试 → 封闭测试（Closed testing）**（不是内部测试！）并发布审核；
2. 审核通过后，创建 Google Group 或添加 **16–20 名** 真实 Android 测试员的 Gmail（留余量防中途退出导致 14 天清零）；
3. 让每位测试员点开 Play 网页/客户端测试邀请链接点击 **“成为测试人员 / Become a tester”** 并真正从 Play 商店安装打开几次；
4. 持续满 14 天期间建议至少推 **1 次小更新**（记录真实收集的改进项），提升生产权限问卷一次过审率；
5. 满 14 天后点击 **申请发布到正式版（Apply for production）**，如实填写测试渠道、收集到的反馈与修复内容，通过后即可向全球发布。

---

## 四、关于赞助入口的合规提醒

- **Play 版应用内与 Play 商店简介中，严禁放置爱发电 / Ko-fi / 微信支付宝赞赏码等外部打赏引导**（Google Play 支付政策对非认证慈善机构的站外打赏链接管控极严）。
- Play 版「关于」页仅保留开源仓库链接（`https://github.com/BeingNoAbility/UvU-Player`），赞助方式统一维护在 GitHub 仓库的 `README.md` 与 `.github/FUNDING.yml` 中。
