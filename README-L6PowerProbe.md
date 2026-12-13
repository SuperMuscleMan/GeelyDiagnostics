# L6PowerProbe 0.1（银河 L6 / Flyme Auto）
 
基于此 fork 的 GeelyDiagnostics 0.15.0 数据源实现，独立 applicationId `com.geelydiagnostics.l6powerprobe`，不覆盖原版。仅用于只读信号研究，不是原厂仪表或安全诊断工具。
 
## 使用
1. 安装 debug APK，车辆安全停稳后启动程序。
2. 点击「开始记录」，程序固定使用 FS12 / Direct HIDL，同时启动原有 ECARX 读取路径。
3. 检查两个数据源连接状态。正常行驶中不操作车机；后台前台服务记录数据，最长30分钟。可按正常车辆使用场景观察纯电、发动机介入、减速等工况，勿刻意制造危险工况。
4. 停车后点击「停止并导出」。最终 JSONL 在 Download/L6PowerProbe；如 MediaStore 失败，界面显示应用专属文件路径。
5. 上传 JSONL，并提供发动机是否真实启动、测试工况的时间段。初始快照与后续回调均保存，源时间戳和采集时间分别保存，重复样本不去重。
 
## 数据范围
- ECARX: 车速、PRND、RPM、SOC、续航、燃油、点火状态、候选电机信号。
- HIDL: 0x21401DA3（FS12 映射 RPM，raw/2 尚未动态验证）、0x21401DA0–0x21401DBF 候选范围、制动/油门/方向盘转角、差分变化候选，以及少量标准属性作为对照。只扫描这些 ID 的可读配置，不启用 OBD2 扫描。
- ECARX 仍使用原项目的完整只读连接及初始化，日志仅保留指定参数。不是全 CAN 抓包。
- 直接记录进入 Repository 的原始快照和回调，先于合并缓存；底层 SDK 可能已有过滤、调频或合并，不能保证捕获每个 CAN 帧。
- JSONL: header / sample / sourceStatus / footer。sample 有 seq, wallMs, elapsedNs, receivedAtMs, sourceTimestampNs, source, id, hex, area, type, raw, float32Bits, status, autoUpdates, display, error。float32Bits 是从上游 raw 文本重建的 IEEE754 位模式，不是直接抓取 Binder 字节。footer 包含 written 和 dropped。队列上限8192、日志约64 MiB，满时停止或计数丢弃；每秒 flush，意外断电可能丢失尾部。无 footer 视为不完整文件。
 
## 构建
```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```
Java 17，Android SDK 35，Build Tools 36.0.0。安装包路径 app/build/outputs/apk/debug/app-debug.apk。
CI: Actions / Android CI / l6power-probe。仅源码提交已确认，编译和实车测试应以实际 CI 与车辆结果为准。
 
## 安全及未验证事项
无车辆写入逻辑、无需 root 或系统改动；不保证新 applicationId 在目标车机具有与原应用相同的厂商访问权限。AOSP 车速/档位此前已观察到占位数据；不得将其作为真实档位。RPM、机械档位、能量流与厂商属性的物理换算仍需实车动态验证。不要把该工具作为驾驶决策依据。
