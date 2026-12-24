"""Generate the AndroidAPM DOCX reports from repository-backed facts (reports are untracked)."""

from __future__ import annotations

from datetime import date
from pathlib import Path

from docx import Document
from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Inches, Pt, RGBColor


DOCS_DIR = Path(__file__).resolve().parent
DIAGRAM_DIR = DOCS_DIR / "architecture" / "generated-diagrams"
REPORT_DATE = date.today().isoformat()
RUNTIME_BASELINE = "develop（以 git log 为准）"


def set_cell_shading(cell, fill: str) -> None:
    """Apply a hexadecimal background color to a table cell."""
    properties = cell._tc.get_or_add_tcPr()
    shading = properties.find(qn("w:shd"))
    if shading is None:
        shading = OxmlElement("w:shd")
        properties.append(shading)
    shading.set(qn("w:fill"), fill)


def set_cell_text(cell, value: str, *, bold: bool = False, color: str | None = None) -> None:
    """Replace a cell's text while keeping report typography consistent."""
    cell.text = ""
    paragraph = cell.paragraphs[0]
    run = paragraph.add_run(value)
    run.bold = bold
    run.font.size = Pt(9)
    run.font.name = "Arial"
    run._element.rPr.rFonts.set(qn("w:eastAsia"), "Microsoft YaHei")
    if color:
        run.font.color.rgb = RGBColor.from_string(color)


def configure_document(document: Document, title: str, subtitle: str) -> None:
    """Configure page layout, styles, and a compact title block."""
    section = document.sections[0]
    section.top_margin = Inches(0.65)
    section.bottom_margin = Inches(0.65)
    section.left_margin = Inches(0.75)
    section.right_margin = Inches(0.75)

    normal = document.styles["Normal"]
    normal.font.name = "Arial"
    normal.font.size = Pt(10)
    normal._element.rPr.rFonts.set(qn("w:eastAsia"), "Microsoft YaHei")

    for style_name, size, color in (
        ("Title", 24, "000000"),
        ("Heading 1", 16, "12355B"),
        ("Heading 2", 12, "1F5A94"),
    ):
        style = document.styles[style_name]
        style.font.name = "Arial"
        style.font.size = Pt(size)
        style.font.color.rgb = RGBColor.from_string(color)
        style._element.rPr.rFonts.set(qn("w:eastAsia"), "Microsoft YaHei")

    title_properties = document.styles["Title"]._element.find(qn("w:pPr"))
    if title_properties is not None:
        border = title_properties.find(qn("w:pBdr"))
        if border is not None:
            title_properties.remove(border)

    heading = document.add_paragraph(style="Title")
    heading.alignment = WD_ALIGN_PARAGRAPH.CENTER
    heading.add_run(title)
    subheading = document.add_paragraph()
    subheading.alignment = WD_ALIGN_PARAGRAPH.CENTER
    run = subheading.add_run(subtitle)
    run.font.size = Pt(11)
    run.font.color.rgb = RGBColor.from_string("52657A")


def configure_table_pagination(table) -> None:
    """Keep rows intact and repeat the header when the table spans pages."""
    for row in table.rows:
        row._tr.get_or_add_trPr().append(OxmlElement("w:cantSplit"))
    header = table.rows[0]
    header._tr.get_or_add_trPr().append(OxmlElement("w:tblHeader"))
    for cell in header.cells:
        cell.paragraphs[0].paragraph_format.keep_with_next = True


def add_summary_table(document: Document) -> None:
    """Add the current source inventory and platform baseline."""
    rows = [
        ("构建单元", "27", "25 个根子项目 + apm-plugin + build-logic"),
        ("主源码", "170", "165 Kotlin + 4 C + 1 proto"),
        ("测试文件", "132", "Gradle 单元测试和 AndroidTest 源文件，另有 5 个 Python 测试文件"),
        ("当前完整测试", "133 suites / 1016 tests", "根 Android 127 / 928 + model 5 / 65；included plugin 另有 1 suite / 23 tests，全部零失败"),
        ("公开 ABI 基线", "24 个发布制品", "23 个非空公开面；apm-bundle 无实现类并保持空基线"),
        ("Android", "compile 36 / min 24", "targetSdk 34；AAR 元数据 minCompileSdk=36 即接入方下限"),
        ("构建栈", "Java 21 toolchain / Gradle 9.6.0", "Gradle daemon JDK 21 / AGP 9.5.2（内置 Kotlin）/ Kotlin 2.2.21"),
        ("运行时代码基线", RUNTIME_BASELINE, "以当前源码和可执行验证为准"),
    ]
    table = document.add_table(rows=1, cols=3)
    table.style = "Table Grid"
    for index, value in enumerate(("项目", "当前值", "说明")):
        set_cell_text(table.rows[0].cells[index], value, bold=True, color="FFFFFF")
        set_cell_shading(table.rows[0].cells[index], "12355B")
    for label, value, note in rows:
        cells = table.add_row().cells
        set_cell_text(cells[0], label, bold=True)
        set_cell_text(cells[1], value)
        set_cell_text(cells[2], note)
    configure_table_pagination(table)


def add_bullets(document: Document, items: list[str]) -> None:
    """Add compact bullet paragraphs."""
    for item in items:
        document.add_paragraph(item, style="List Bullet")


def add_capability_table(document: Document) -> None:
    """Describe capabilities without presenting configured flags as implementations."""
    rows = [
        ("生产安全入口", "Strict profile、显式 consent、撤回清理", "初始化前 fail closed；停止 delivery 后清理 queue/outbox/IPC"),
        ("Collector Wire V2/V3", "Typed fields、occurrence、standard resource、batch ID、size、exact ACK", "V3 为 strict；V2/legacy 保留兼容"),
        ("关键事件与损失证据", "Crash/ANR sync hand-off、drop reason/priority", "CRITICAL IPC 仅在同步存储接受后删除；失败保留重试且宿主 crash handler 始终委托"),
        ("自动生命周期接入", "Memory、Crash、ANR、Launch、FPS、GC、Render、Thread", "SDK 初始化后可运行；仍受权限、API 和设备限制"),
        ("时间与快照语义", "epoch collector 时间 + 单调 duration/window；异步事件 map 冻结", "避免系统时间跳变和宿主后续修改污染已发生事件"),
        ("跨层字节预算", "Dispatcher 8 MiB；IPC 4 MiB/256 KiB/1 MiB/16 MiB；SQLite 256 KiB/64 MiB", "各层按 retained estimate、encoded/file bytes、durable payload 的真实资源维度独立限界"),
        ("真机开销门", "A/B 启动、主线程、CPU、PSS、功耗、磁盘、热、离线重启", "历史三项 microbenchmark 与 Redmi 原预算 smoke 通过；现行五项 gate 新增 Dispatcher 常态/满队列准入且待真机执行，三 lane/六工件矩阵及 provenance 门禁已固化"),
        ("显式 API 接入", "Network、SQLite、IPC、WebView、ThreadPool、Battery、IO", "由宿主在真实调用点安装 wrapper 或传入 executor/耗时/错误"),
        ("运行时接入自检", "hostIntegrationSnapshot 模块/注册/调用证据", "只存枚举、计数、时间戳；无流量不能被误判为静态接入失败"),
        ("构建期插桩", "ASM slow-method", "AGP instrumentation API；需应用 Gradle 插件"),
        ("事件管线", "eventId → Dispatcher → SQLite claim lease → Uploader", "owner 确认成功后删除，语义为至少一次"),
        ("安全输入边界", "Strict JSON/Ed25519、durable UTF-8、canonical ACK、PII fixed corpus", "固定种子回归覆盖截断/位翻转/深层与重复 key/字段名变体；不冒充持续 fuzz 或渗透测试"),
        ("扩展", "Trace、OTel exporter", "Trace 为进程内 span；OTel exporter 仅做事件映射"),
        ("不支持的全局 Hook", "Binder hidden Hook、WebView 全局接管、通用线程泄漏、GPU overdraw", "旧兼容字段已在 0.2.0 移除；不伪装成自动能力"),
    ]
    table = document.add_table(rows=1, cols=3)
    table.style = "Table Grid"
    for index, value in enumerate(("接入形态", "范围", "真实边界")):
        set_cell_text(table.rows[0].cells[index], value, bold=True, color="FFFFFF")
        set_cell_shading(table.rows[0].cells[index], "1F5A94")
    for kind, scope, boundary in rows:
        cells = table.add_row().cells
        set_cell_text(cells[0], kind, bold=True)
        set_cell_text(cells[1], scope)
        set_cell_text(cells[2], boundary)
    configure_table_pagination(table)


def add_diagram(document: Document, filename: str, caption: str) -> None:
    """Embed a generated diagram when the PNG exists."""
    path = DIAGRAM_DIR / filename
    if not path.exists():
        return
    paragraph = document.add_paragraph()
    paragraph.alignment = WD_ALIGN_PARAGRAPH.CENTER
    paragraph.paragraph_format.keep_with_next = True
    paragraph.add_run().add_picture(str(path), width=Inches(6.35))
    caption_paragraph = document.add_paragraph(caption)
    caption_paragraph.alignment = WD_ALIGN_PARAGRAPH.CENTER
    for run in caption_paragraph.runs:
        run.italic = True
        run.font.size = Pt(8)
        run.font.color.rgb = RGBColor.from_string("52657A")


def add_footer(document: Document) -> None:
    """Add a source-of-truth footer to each section."""
    seen_footer_parts: set[str] = set()
    for section in document.sections:
        footer_part = str(section.footer.part.partname)
        if footer_part in seen_footer_parts:
            continue
        seen_footer_parts.add(footer_part)
        paragraph = section.footer.paragraphs[0]
        paragraph.alignment = WD_ALIGN_PARAGRAPH.CENTER
        run = paragraph.add_run(
            f"Generated {REPORT_DATE} from the local AndroidAPM repository; "
            "volatile status belongs in docs/Android_APM_项目文档.md"
        )
        run.font.size = Pt(8)
        run.font.color.rgb = RGBColor.from_string("6B7785")


def build_status_report() -> Document:
    """Build a source-backed current-state and gap report."""
    document = Document()
    configure_document(
        document,
        "AndroidAPM 当前能力与生产差距报告",
        f"本地源码事实快照 · {REPORT_DATE}",
    )

    document.add_heading("结论先行", level=1)
    document.add_paragraph(
        "AndroidAPM 是面向宿主应用的多模块 Android APM SDK。事件经有界队列进入 SQLite outbox，再由可注入的上传器交付。"
        "当前构建使用 Gradle 9.6.0、AGP 9.5.2 和 JDK 21，接入方使用 JDK 21 与 compileSdk 36 或以上。"
        "本地构建、CI 和参考 Collector 验证已有记录。生产 Collector 部署与真机 24h/72h 验收仍需单独执行。"
        "完整的同期证据见项目文档与历史验证记录。"
    )
    add_summary_table(document)

    document.add_heading("能力矩阵", level=1)
    add_capability_table(document)

    document.add_heading("数据交付语义", level=1)
    add_bullets(
        document,
        [
            "Strict production profile 在创建 SDK 资源前校验显式 consent、HTTPS/自定义 uploader、SQLite、PII 与 debug logging。",
            "Consent revoke 不做优雅 drain；停止 delivery 后清理活动队列、SQLite/File outbox 与 IPC hand-off 文件。",
            "V2/V3 protobuf envelope 按实际编码字节拆批；2xx 只有 schema、batchId 和事件数精确 ACK 才删除 outbox。",
            "Dispatcher 同时受 2048 条和 8 MiB 估算字节预算约束；IPC 与 SQLite 另按 encoded/file/durable bytes 独立限界。",
            "SQLite outbox 支持进程重启后的持久化恢复，并在上传确认成功后删除。",
            "当前语义是 acknowledged at-least-once；稳定 eventId 已贯穿 wire/storage，服务端仍须幂等。",
            "SQLite 写事务提供多消费者 claim/lease/expiry、owner-aware ACK/failure 和 shutdown release。",
            "持久化 codec V4 保留 V3 typed scalar、append occurrence，并兼容读取 V1/V2/V3；任意对象仍安全降级为字符串。",
            "安全边界在分配、递归和验签前生效：durable 拒绝非法 UTF-8、截断和尾随字节，remote-config 限制 bytes/depth/nodes 并拒绝重复 key，V2 ACK 仅接受规范正十进制；"
            "固定种子语料覆盖协议与 PII 变体，但不替代生产渗透测试。",
            "apm-uploader 保持底层依赖方向，同时以模块内命名工厂显式治理 worker/scheduler 的 daemon 与 MIN_PRIORITY。",
            "Dispatcher 在 self-monitor 开启时以固定无逐样本分配直方图输出六阶段 count、平均、P95 上界和最大延迟；满队列高优先级替换按固定优先级 FIFO 扫描而不再复制排序全队列，AndroidX gate 新增常态与满队列准入；"
            "关闭时跳过计时，阶段证据不自动触发并行化。",
            "ApmDiagnostics 以固定大小、无宿主值的 hostIntegrationSnapshot 区分模块运行、当前 registration 与会话内调用证据；"
            "NO_RUNTIME_EVIDENCE 只表示本会话尚未发生相应流程。",
            "Device-soak UID 功耗优先读取 package-scoped 值，OEM 隐藏时精确读取 current checkin pwi；"
            "累计值必须严格增长，平坦零值、回退、坏值和错误 UID 继续 fail closed。",
            "Device-soak schema v3 绑定 APK、clean source、matrix/budget/runner 哈希、lane 与完整设备身份；"
            "aggregate gate 要求同一 APK/source、全部 lane/profile 以及 OEM/设备/reset 多样性。",
            "发布候选门禁校验 25 个 Maven 坐标、Bundle/Gradle 插件依赖图、AAR 的 minCompileSdk=36、Java 21 字节码与 ZIP 安全，"
            "生成逐文件 SHA-256 manifest 和 SPDX SBOM；真实外部 staging/promotion 仍需平台凭据。",
        ],
    )
    add_diagram(document, "android-apm-event-pipeline.png", "图 1：事件从采集到确认删除的真实管线")

    document.add_heading("走向生产的优先级", level=1)
    priorities = [
        ("P0", "把已联调的参考 Collector 部署到 PostgreSQL/TLS staging，完成鉴权、限流和隐私治理"),
        ("P0", "验收并发 eventId 幂等、commit uncertainty、ACK 丢失、重放与死信"),
        ("发布前", "在受控设备实验室按原预算执行 24h/72h、长稳功耗、热与磁盘验收"),
        ("P1", "按已固化的真机/OEM/API 矩阵执行 native、ANR、多进程和长期离线实测"),
        ("P1", "建设 Native 符号上传/后台符号化；用平台凭据完成外部 Maven staging/promotion"),
        ("P2", "建设查询、聚合、告警、版本对比与 SDK 自身健康观测"),
    ]
    table = document.add_table(rows=1, cols=2)
    table.style = "Table Grid"
    set_cell_text(table.rows[0].cells[0], "优先级", bold=True, color="FFFFFF")
    set_cell_text(table.rows[0].cells[1], "工作项", bold=True, color="FFFFFF")
    for cell in table.rows[0].cells:
        set_cell_shading(cell, "12355B")
    for priority, item in priorities:
        cells = table.add_row().cells
        set_cell_text(cells[0], priority, bold=True)
        set_cell_text(cells[1], item)
    configure_table_pagination(table)

    add_footer(document)
    return document


def build_architecture_report() -> Document:
    """Build an implementation-oriented architecture report."""
    document = Document()
    configure_document(
        document,
        "AndroidAPM 架构与模块报告",
        f"代码、构建与集成边界 · {REPORT_DATE}",
    )

    document.add_heading("架构概览", level=1)
    document.add_paragraph(
        "架构以 apm-core 为编排中心，以 apm-model、apm-storage、apm-uploader 形成数据底座；"
        "15 个监控模块负责采集或接收宿主埋点，apm-trace 与 apm-otel-exporter 提供扩展能力，"
        "apm-bundle 提供单依赖完整客户端分发，"
        "apm-plugin 在构建期完成慢方法插桩，apm-benchmark 提供非发布真机开销入口。"
    )
    add_diagram(document, "android-apm-overview.png", "图 1：客户端 SDK 总体结构")

    document.add_heading("模块依赖原则", level=1)
    add_bullets(
        document,
        [
            "监控模块通过 apm-core 上报，不直接操作 SQLite 或 HTTP。",
            "apm-uploader 不反向依赖 apm-core；因此保留模块内执行器和注入式 UploaderLogger，"
            "其 worker/scheduler 由本地命名工厂显式设置 daemon 与 MIN_PRIORITY。",
            "apm-plugin 与 build-logic 是 included build，不属于根 Gradle 子项目。",
            "apm-bundle 只聚合发布依赖，不承载运行时实现，也不自动应用慢方法插件。",
            "sample app 是接入示例和冒烟入口，不是生产 collector。",
            "单 dispatcher worker 保留顺序语义；sdk_health 的六阶段 count/平均/P95 上界/最大延迟字段"
            "用于先归因再决定是否分区或并行。",
            "显式宿主接入状态由 7 个固定枚举槽记录 module/registration/observation/time；"
            "不保留 URL、SQL、路径、WebView 或 executor，init/stop 定义证据会话边界。",
            "apm-benchmark 不进入 Maven publication；microbenchmark 固定 time/allocation，device-soak 固定 A/B/资源/时长/重启证据，并区分 enabled 绝对 CPU 门禁与 control/delta 归因；OEM 禁止 pm clear 时只对所选 sample APK 卸载重装并记录 provenance。",
            "device-soak 仅对只读证据命令做三类 ADB transport 瞬断的有界重试；smoke/long 默认窗口为 30/300 秒、绝对上限 600 秒，副作用命令不自动重放，工件保留 window/retry count。",
            "device-soak UID 功耗可从精确 current-checkin pwi 回退采集，但累计值必须严格增长；"
            "当前 Redmi 五分钟诊断仍为零，不能把零值写成通过；2026-07-25 的 24h 重试主动取消且无 JSON，"
            "长 profile 保留到预生产受控设备实验室执行。",
            "device-soak schema v3 绑定 exact APK/source/matrix/budget/runner/lane/device provenance；"
            "三 lane/六工件 aggregate gate 检查完整性、OEM/设备/reset 多样性和单 APK/source 一致性，"
            "plan-only 校验不产生真机结论。",
            "四个 Gradle build root 以 SHA-256 verification metadata 固定外部构建依赖；"
            "发布候选同时覆盖 23 个根制品、apm-plugin 和插件 marker，并输出 manifest/SPDX SBOM。",
        ],
    )
    add_diagram(document, "android-apm-module-dependencies.png", "图 2：主要模块依赖方向")

    document.add_heading("监控模块与接入方式", level=1)
    add_capability_table(document)
    add_diagram(document, "android-apm-monitoring-modules.png", "图 3：监控模块按接入方式分组")

    document.add_heading("慢方法插桩", level=1)
    document.add_paragraph(
        "apm-plugin 使用 AGP instrumentation API 访问字节码，在命中的方法入口和出口写入计时逻辑。"
        "是否插桩由插件配置、包过滤和阈值共同控制；该能力需要宿主显式应用插件，不能描述为全局零侵入。"
    )
    add_diagram(document, "android-apm-slow-method-instrumentation.png", "图 4：构建期插桩与运行时上报")

    document.add_heading("验证入口", level=1)
    document.add_paragraph("仓库的标准验证链如下，最终结果以项目状态文档和实际命令输出为准：")
    for command in (
        "python tools/verify_ci.py",
        "python tools/verify_collector_e2e.py --server-repo <AndroidAPM-Server checkout>",
        "./gradlew apiCheck",
        "./gradlew -p apm-plugin apiCheck",
        "python tools/verify_api_baselines.py",
        "python tools/verify_supply_chain_metadata.py",
        "python tools/verify_release_candidate.py",
        "./gradlew assembleDebug",
        "./gradlew testDebugUnitTest",
        "./gradlew -p apm-plugin test",
        "./gradlew :apm-benchmark:assembleRelease :apm-benchmark:compileReleaseAndroidTestKotlin",
        "./gradlew :apm-benchmark:verifyReleasePerformanceBudgets",
        "python -m unittest discover -s apm-benchmark/tests -p test_*.py",
        "./gradlew :apm-benchmark:verifyDeviceSoakFromResults -PapmDeviceSoakResults=<json> -PapmDeviceSoakProfile=<profile>",
        "./gradlew lintDebug",
        "./gradlew assembleRelease",
    ):
        paragraph = document.add_paragraph()
        run = paragraph.add_run(command)
        run.font.name = "Consolas"
        run.font.size = Pt(9)

    document.add_heading("文档治理", level=1)
    add_bullets(
        document,
        [
            "当前状态唯一主入口：docs/Android_APM_项目文档.md。",
            "便携交接入口：docs/PROJECT_HANDOFF.md。",
            "架构细节：docs/architecture/00_整体架构.md 与对应模块文档。",
            "版本与公开面规则：docs/API_COMPATIBILITY.md；CI 只检查已提交 ABI，不自动覆盖基线。",
            "发布、签名、依赖 checksum、SBOM 与外部仓库边界：docs/RELEASE_PROCESS.md。",
            "云端、发布和真机设备实验室清单由独立 AndroidAPM-Server 仓库的 docs/云端待建设清单.md 维护。",
            "DOCX、SVG 和 PNG 是派生产物；出现冲突时以源码和 Markdown 为准。",
            "历史原始附件已移除，不再作为文档交付或当前事实来源。",
        ],
    )

    add_footer(document)
    return document


def save(document: Document, filename: str) -> Path:
    """Save a report beside this generator and return its path."""
    output = DOCS_DIR / filename
    document.save(output)
    return output


def main() -> None:
    """Generate both on-demand reports."""
    outputs = [
        save(build_status_report(), "APM_对比报告.docx"),
        save(build_architecture_report(), "APM_框架对比报告.docx"),
    ]
    for output in outputs:
        print(output)


if __name__ == "__main__":
    main()
