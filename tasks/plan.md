# QMusic Watch 使用统计

经确认的 [统计方案](../specs/watch-presence.md)：

1. 先定义独立的安装密钥、同意范围、注销清除和心跳契约，匿名与分享资料分开。客户端测试覆盖账号变化和活动周期。
2. 连接手表生命周期、播放状态和设置入口。正式包保持 0.9.18 (48)，验签并单独交付，不发布更新。
3. 在私有后台增加独立的 SQLite 记录、接口和管理员视图，合成数据验证权限、去重、统计时区及清除。
4. 检查线上基线并备份，再部署局部改动；验证授权、拒绝未登录、更新及共享服务。保留回滚路径。

# QMusic Watch direct transport plan

1. Preserve `ControlPlaneClient` and its cached feature switches on `heyboxlite.xyz`.
2. Retain the existing server-generated QQ/WeChat QR flow as the sole QQ Music gateway exception.
3. Send post-login musicu, legacy search/profile, lyrics, library, playlist and stream requests directly to official QQ Music hosts.
4. Restrict media and image loading to explicit QQ/Tencent HTTPS host families.
5. Repair favorite writes with the current SongFav contract plus directory-201 fallback.
6. Remove gateway credential migration and the server auth-refresh route; retain only server QR create/poll.
7. Run unit tests, direct-route audits and the canonical release build for version `0.9.9 (39)`.
8. Publish `0.9.9 (39)` to the existing server update channel after Ronan's explicit release request.

## API compatibility follow-up (no release)

1. Implement explicit search parsing and paging, daily songs and cloud history. Retain local data through upstream failures.
2. Confirm playlist mutations, then connect independent library sections and account-wide confirmed likes.
3. Add expiry-aware renewal and on-demand quality details, without more work on the startup render path or relaxed entitlement checks.
4. Verify fixture behavior and the canonical Release build; push only these client changes without publishing an update.
