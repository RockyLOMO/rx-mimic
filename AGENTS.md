# rx-mimic 项目 AGENTS 指南

## 项目定位

- 本项目当前以 `JDK21 + Playwright` 为准，`Selenium` 已移除。
- 仅先支持 `Chrome`，其他浏览器暂不考虑。

## 第一原则（强制 · 最高优先级）

**唯一目标：防止被反爬识别，尽可能模拟真人操作。**

所有设计、改代码、加参数、写指纹脚本、做性能优化，都必须先过这一关：

1. **会不会让页面/风控更容易判定为机器人？**
2. **是不是更接近真实用户用本机 Chrome 手工操作？**

与此冲突时，以下一律让步：吞吐、并发、代码省事、测试方便、固定环境复现。

### 落地约束

| 维度 | 要求 |
|---|---|
| 浏览器 | 本机真实 Chrome（`channel=chrome`）+ 持久化 profile；不用 Playwright 自带测试浏览器冒充 |
| 操作 | 必须使用 Playwright / `Browser` 原生鼠标、键盘、输入、点击、滚动、拖拽；随机延迟、轨迹、悬停；禁止用 JS 合成业务点击/输入，即使原生失败也不例外 |
| 指纹 | 只**去除自动化特征**（webdriver、automation 标志等）；**禁止**硬编码 GPU/CPU/语言/时区等“某台开发机”参数 |
| 环境 | 语言/时区/UA/硬件默认跟**运行机器 + 本机 Chrome/profile**；配置为空不要强行覆盖 |
| 脚本 | 少 JS 补丁；能不 `defineProperty` 就不改原型（改原型本身可被检测） |
| 启动参数 | 禁止 `--no-sandbox`、`--enable-automation` 等测试向黄条/特征；沙箱保持开启 |
| 登录/验证码 | 登录复用现有会话与人工接管；滑块保留已实现的自动验证，人工仅作兜底，不剔除自动流程 |

### 反例（禁止）

- 为通过某检测站而伪造与 OS 冲突的 WebGL/硬件信息  
- 默认强制 `zh-CN` / 固定时区 / 固定 UA，换机后仍写死  
- 用 JS 强改 `navigator.language` 却与真实 Chrome 请求头不一致  
- 为提速默认 headless、拦图字体、关掉 humanInput  
- 为省事全局 `dispatchEvent` 代替真实点击  

## 指纹与运行环境匹配（从属于第一原则）

- 指纹相关能力必须与**运行机器**匹配，禁止写死开发机参数。
- 含：语言、时区、本机 Chrome 路径/版本、UA（默认不覆盖）、硬件并发、GPU 等。
- 配置为空：不覆盖，交给本机 Chrome + profile + 系统；显式配置才覆盖。
- 指纹脚本只做“去自动化特征”，不做与当前 OS/硬件冲突的伪造。
- **驱动说明**：不用 Selenium ChromeDriver。Playwright 驱动随 Maven 依赖；浏览器用本机 Chrome（`PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`）。初始化探测本机 Chrome 并记版本，缺失则报错，不下载测试浏览器冒充。
- **驱动与临时目录**：普通临时文件继续放在系统 `%TEMP%` 目录（不改写 `java.io.tmpdir`）；仅将 Playwright 驱动解压目录（`playwright.driver.tmpdir`）放在当前运行时目录下的 `data/playwright-driver`（随启动清理旧残留），避免被系统定时临时目录清理任务误删。

## 部署与远端约束

- **必须通过 GitHub Actions 部署 AnZhi server**：涉及 `rx-mimic` 源码、`deploy/app-crawler/service.ps1` 或运行配置脚本的变更，一律优先修改代码库并提交推送，再通过 GitHub Actions（`.github/workflows/java-ssh-crawler.yml`）构建并部署到 AnZhi server；**禁止**绕过 CI 直接通过 SSH 手动部署 JAR、热改线上文件或直接覆盖 `D:\rx-mimic\scripts\service.ps1`（只读查看状态/日志排查除外）。

## 通用抓取原则

- 任务执行前**不再**访问 `https://bot.sannysoft.com/`：生产配置 `preflightEnabled: false`。「先去 bot 检测站、再去目标站」会同时写进 profile 历史和请求时序，是比任何指纹项都强的自动化签名。需要自检时把 `preflightUrl` 指向本地 fixture 页面，或临时开 `forcePreflight` 单次排查，不在生产常开。
- 定位标记属性不得使用固定命名空间。调用点写死的 `data-rx-*` 由 `DomMarker` 在浏览器层统一改写成按 profile 派生的随机前缀（脚本正文、选择器、脚本参数三路都收口），归还浏览器前用 `scrubDomMarkers()` 清掉本次打的所有标记。新增标记请继续沿用 `data-rx-*` 字面量写法，由 `DomMarker` 负责改写，不要在调用点自行拼随机名。
- 进入登录页 → 人工接管；程序只等待和恢复后续流程。
- 初始页、登录等待、人工接管时长均可配置。
- 公共前置流程复用，任务内不重复造轮子。
- 页面操作必须使用 `Browser` 封装的 Playwright 原生点击/输入/移动/拖拽。JS 仅用于读取 DOM/状态、定位及标记目标；禁止通过 `element.click()`、设置 `value`、原型 setter、`dispatchEvent` 或合成键盘事件执行业务交互，原生操作失败时也不得退回这些方式。
- 原生操作失败应重新定位、等待页面就绪或明确返回失败；输入后读取实际值验证，不能通过 JS 写值伪造成功。
- 已实现的自动滑块验证流程、算法与自动优先/人工兜底顺序保持不变；以上要求不能作为删除自动验证或改为全人工的理由。

## 本地验证约定

- 本地验证/测试类默认显式 `debugEnabled=true`。安智 `application-prod.yml` 当前也打开，用来看远程每步页面；没有排查需要时再关。
- 服务进程同一台机器只允许一个实例，互斥量是 `Global\rx-mimic-service`。第二个进程打印 `rx-mimic service is already running.` 后退出。JVM 关闭 AWT headless，桌面截图才能抓到屏幕。
- 同一个 Chrome profile 仍只开一个浏览器。多标签默认 2 个，只用来提前打开下一个排队任务的起始页；页面操作和滑块拖拽仍串行，一次只操作前台标签。不要把 tabSlots 当成并行任务数，maxActive 保持 1。多账号多 profile 以后再做。
- 本地验证默认通用 Chrome profile（`common`），复用人工登录态。
- `debugEnabled=true` 时保存关键步骤 HTML、当前标签视口 PNG，以及整张桌面 PNG，并在 info 日志打一行 `TASK_TIMING`（导航、页面 HTTP、滑块、截图等节点和 otherMs）。调试文件有保留期和容量上限。桌面查看是 `GET /internal/debug/desktop`，只接受本机回环上的管理员密钥。默认关闭；安智 `application-prod.yml` 打开。
- 未指定 `debugOutputDir` 时写到项目约定本地调试目录。
- 抓取类验证完成后回复中打印核心结果与明细。

## 代码与测试

- 京东单条转链 `getPromotionUrl` 支持请求级 `fast`（默认 `false`）。用户显式启用时允许在登录/预检通过后先尝试已有 AJAX 通道、减少额外噪点及节奏停顿；仅该任务生效，不修改共享配置或其它任务。页面回退仍使用原生输入/点击，保留自动滑块、登录等待、推广位及结果完整性检查。

- 改任务流程后补充单测或验证记录。
- 关键抓取变更后至少一次本地集成验证。
- 京东现行说明只维护 `docs/jd.md`，淘宝现行说明只维护 `docs/tb.md`。历史验收、方案和专题笔记放 `docs/reference/`，不要写回现行说明。
- 更新 `pom.xml` 或代码后，若存在 `../xiaofan`，须构建 `crawler-api` 并同步到 xiaofan：
  1. 本仓库：`mvn -B -pl crawler-api -am -Dmaven.test.skip=true package`，产物 `crawler-api/target/crawler-api-1.0.jar`（`jar` 不是生命周期阶段）
  2. 覆盖 `../xiaofan/xiaofan-fanli-bootstrap/lib/org/rx/crawler-api/1.0/crawler-api-1.0.jar` 并核对 SHA-256 一致；`xiaofan-bootstrap/` 是改名前的旧目录，不要再往那里拷
  3. 同目录的 `crawler-api-1.0.pom` 保持为无 `<parent>` 的独立 pom：xiaofan 和 CI 都解析不到 `org.rx:rx-mimic`，带上 parent 会让 xiaofan-fanli-bootstrap 的依赖解析失败
  4. 在 `../xiaofan` 验证 `mvn -B -pl xiaofan-fanli-bootstrap -am -Dmaven.test.skip=true compile`；不需要 `install:install-file`，该模块的 `projRepo` 直接指向 `lib/`，CI 也是把 `lib/` 拷进本地仓库
