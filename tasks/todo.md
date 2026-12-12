# QMusic Watch checklist

## 手表交互与可靠性

- [x] SearchParserTest / ApiClientAuthRobolectricTest：可用结果不因分页缺项丢失，重试不刷新登录。
- [x] WatchLyricsRobolectricTest：浏览时能找到当前行，点回与自动归位不跳播放进度。
- [x] WatchLayoutRobolectricTest：会员时间分组、窄屏及大字无省略。
- [x] QueueTest / PlaybackSettingsRobolectricTest：随机顺序可见、循环洗牌、原序恢复。
- [x] UpdateManagerTest：验证中断续传、校验和安装兼容；构建、验签，不发布。

回归：408 项 JVM / Robolectric 测试通过，Release lint 无错误。线上旧版更新入口可取到与发布记录一致的 APK；备用安装入口采用模拟系统行为验证，仍需华为手表实测。

## 使用统计

- [x] 同意状态与上传：未同意零请求，撤回可重试；验证 PresenceTest、SettingsStoreTest。
- [x] 界面与生命周期：前台或播放才上报，验证应用和播放测试、签名及版本。
- [x] 独立后台：合成样本验证时区、去重、过期和权限；验证管理前端构建。
- [x] 生产验收：备份后部署，检查隔离、健康与旧版更新，删除验证样本。

## Direct QQ Music migration

- [x] Existing server QQ and WeChat QR creation/polling retained
- [x] Direct musicu, search and profile transport
- [x] Direct official stream, cover and avatar URLs
- [x] Current favorite contract with directory-201 fallback
- [x] Existing server feature switches still gate client behavior
- [x] No post-login QQ credential or business payload reaches `heyboxlite.xyz`
- [x] Full tests, signing build and source audit pass

## Current client quality

- [x] 方屏首页、搜索、歌单、歌词和播放器的紧凑布局
- [x] QQ/微信扫码登录及账号隔离缓存
- [x] Media3 后台播放、队列、耳机按键和播放状态恢复
- [x] 单行歌词高亮、翻译开关、时间校准和点击跳转
- [x] 离线缓存、存储检查、失败重试和缓存锁定
- [x] 播放列表拖动、排序、逐首选择和重复项处理
- [x] 设置、日志导出、定时关闭和三态主题

## Verification

- [ ] API 24 and API 36 device smoke tests
- [ ] 480x480 screenshot and touch regression pass
- [ ] Wi-Fi/LTE handoff, process recreation and Bluetooth reconnect pass
- [x] Re-check signing configuration before any requested release

## Release policy

- [x] Keep Android version unchanged for ordinary fixes
- [x] Publish `0.9.9 (39)` after Ronan explicitly requested a server release

## API compatibility follow-up

- [x] Search, recommendations and history: validate shape, pagination and offline data retention with fixtures.
- [x] Library: validate independent refresh, write acknowledgement and like read-back.
- [x] Session and audio: validate near-expiry renewal and distinguish unknown file availability from absence.
- [x] Run the full test suite, lint and original-signer Release build without publishing an update.
- [ ] Compare behavior on a physical watch with authorized QQ and WeChat accounts.
