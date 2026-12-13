# 用端上 Agent 解析试卷

目标：用户在「导入原始文档」里选一个文件，App 用 Google ADK 的 agent 把它解析成试卷。
没有新增聊天/问答入口，导入链路和原来完全一致，只是解析执行从直接 HTTP 调用换成了 ADK。

## 链路

```
PaperListFragment（导入原始文档）
  └─ AiPaperParser（薄启动器）
       └─ InMemoryRunner
            └─ PaperOrchestratorAgent（ADK LlmAgent，自主编排）
                 ├─ extract_document     抽取 txt/md/docx/xls/xlsx/pdf/图片
                 ├─ read_text            读取窗口，确认题目边界
                 ├─ parse_segment        对选定区间调用 ChunkParser
                 ├─ dedupe_questions     模板回显过滤 + 去重
                 └─ save_paper           唯一落库操作
```

抽取、OCR、分段、并发、解析、去重都由 agent 通过工具调用决定；代码只提供工具实现，
`save_paper` 是唯一写数据库/缓存的地方。`parse_segment` 每次对 `[start,end)` 文本调用
一个独立的 `LlmAgent`；并发数量由 agent 决定，工具侧只保留 8 个的安全上限。

相关文件：

- `app/src/main/java/com/gorden/dayexam/agent/PaperOrchestratorAgent.kt`：自主编排 agent + 工具。
- `app/src/main/java/com/gorden/dayexam/agent/ChunkParser.kt`：单段文本 → 题目 JSON。
- `app/src/main/java/com/gorden/dayexam/parser/AiPaperParser.kt`：薄启动器。
- `app/src/main/java/com/gorden/dayexam/parser/QuestionDetailJsonParser.kt`：模型输出解析。
- `app/src/main/java/com/gorden/dayexam/agent/PaperParserModel.kt`：按设置构建模型。
- `app/src/main/java/com/gorden/dayexam/parser/extract/`：文件格式注册表。
- `app/src/main/assets/parse_prompt.txt`：agent 系统指令。
- `app/src/main/assets/question_template.json`：字段结构示例。

## Agent 编排

`PaperOrchestratorAgent` 的系统提示词给出目标 + 必须遵守的流程：先 extract，再按
`[0, length)` 规划连续分段（单段 ≤ 8000 字符），全部分段解析完再 dedupe、save；具体的
分段大小、边界、并行数量和重试策略仍由模型判断，不由 prompt 写死窗口。

工具描述负责说明每个工具能做什么；工具本身只做必要的前置/正确性校验：

- 没 `extract_document` 不能读/解析；
- 读取最多 20 次（安全上限）；
- `parse_segment` 最多 500 次、单段最多 8000 字符（安全上限，避免超出模型上下文），
  段长仍由 agent 决定；普通文本分段会自动在两侧补 500 字符重叠并**对齐到整行**，避免题目被切在边界后跳过；
- 表格（`BLOCKS`）文档的分段区间会被向外扩到完整题块边界，避免一行题被切断后按提示词跳过；
- 表格分段解析完会做一次题块完整性检查：区间内「像题目但没有被解析结果覆盖」的题块会单独
  补解析（每段最多 20 个、整次导入最多 80 个），补解析结果同样经过 `dedupe_questions`；
- 去重按**归一化后**的 key 比较（去空白/标点/填空线、统一大小写，图片保留 hash），
  所以分段边界重叠、补解析产生的「同一道题、排版略有差异」会被合并；表格表头行会被丢弃；
- `save_paper` 会校验分段是否覆盖 `[0, length]`、是否先 dedupe；
- `save_paper` 是唯一写 Room / `questions.json` 的工具。

## 提示词

`parse_prompt.txt` 现在按 agent 系统指令来写，并针对分块解析做了约束：

- 只输出 JSON 数组，不要 Markdown 围栏、解释或注释。
- 只解析片段内**完整**出现的题目；被截断的题目直接跳过，不补全、不猜测。
- 缺少题号/题型标记（如表格没有 Type 列）时按选项和答案推断题型，完整的行不要跳过。
- 选项只进 `options`，答案只进 `answer`，题号/分值等排版信息去掉。
- 单选 `optionAnswer` 恰好 1 个下标；多选升序去重；判断题用 `tfAnswer`；
  填空/问答用 `commonAnswer`；下标必须小于 `options` 长度。
- 填空/问答缺答案可保留；单选/多选必须有答案，否则跳过，避免产出无法判分的题。
- 片段里没有完整题目时输出 `[]`，不要用示例题目填充。

`question_template.json` 改成 **5 种题型各 1 道中性示例**（填空/判断/单选/多选/问答），
并在提示词里明确「仅示意字段，禁止照抄」。解析器还会过滤掉题干里含
「示例题干 / 请勿照抄」的模板回显，避免模型把示例当成真实题目写进试卷。

字段结构示例放在 **user 消息开头**，系统指令保持纯文本规则。这样既避免
「不要 Markdown 标记」和模板围栏互相矛盾，也避免 ADK 对系统指令里的
`{...}` 做会话变量替换时误伤 JSON。

## 模型输出容错

严格 Gson 解析会被模型的细微格式偏差整块打断。`QuestionDetailJsonParser`
现在接受这些常见变体：

- `body` / `options` / `commonAnswer` 里的裸字符串，自动包装成 `Element`。
- `optionAnswer` 里的数字、字母（`A`）、字母串（`BD`）、数字字符串。
- 字符串形式的 `tfAnswer`（`对/错`、`true/false`）。
- 非数组包裹（`{"questions": [...]}` 或单个题目对象）。

同时做单题校验：题干过短、只有「选项/答案」等占位文本、选择题少于 2 个选项的题
会被丢弃，不会再因为一道坏题丢掉整个分块。

## 模型配置

跟随设置页的「AI 模型选择」：

- DeepSeek：`https://api.deepseek.com`，`deepseek-chat`。
- Gemini：`https://generativelanguage.googleapis.com/v1beta/openai/`，
  `gemini-2.5-flash-lite`（OpenAI 兼容端点）。

ADK 自带的 `Gemini` 类在 Android 上不支持直接传 API Key，所以统一用
`ChatCompletions`；以后要换 Firebase AI Logic，只需替换 `PaperParserModel`。

## 扩展文件格式

格式处理被抽到了 `parser/extract` 的注册表里，解析 agent 本身不关心文件类型：

```
parser/extract/
  DocumentExtractor.kt       接口 + ExtractedDocument + ChunkingStrategy + 注册表
  TxtDocumentExtractor.kt    txt / md
  DocxDocumentExtractor.kt   docx
  ExcelDocumentExtractor.kt  xls / xlsx（按题块分块）
  PdfDocumentExtractor.kt    pdf（PdfBox-Android，文本型 PDF）
  ImageDocumentExtractor.kt  png/jpg/webp/bmp/tiff/gif（DeepSeek OCR）
  DeepSeekOcrClient.kt       扫描 PDF / 图片的 OCR 客户端
```

新增格式只需要三步：

1. 实现 `DocumentExtractor`，返回 `ExtractedDocument`。
2. 选择 `ChunkingStrategy`：`LINES`（纯文本）或 `BLOCKS`（按语义块，如 Excel 题块）。
   orchestrator 会把 `BLOCKS` 的块区间作为 `blocks` 返回给 agent，agent 可直接按块解析。
3. 在 `DocumentExtractors.extractors` 里注册。

例如以后接 PDF：

```kotlin
class PdfDocumentExtractor : DocumentExtractor {
    override val formatName = "pdf"
    override val extensions = setOf("pdf")

    override suspend fun extract(file: File): ExtractedDocument =
        ExtractedDocument(
            format = formatName,
            text = pdfText(file),          // PdfBox / 其他解析库
            chunking = ChunkingStrategy.LINES,
        )
}
```

图片 OCR、`.doc` 转换、epub 等同理；解析 agent、提示词、去重和落库都不需要改。
遇到未注册的扩展名会抛出 `UnsupportedDocumentFormatException`，UI 会直接提示
「不支持的文件格式」和当前支持的扩展名，而不是抛一堆堆栈。

PDF 优先用本地 PdfBox 抽文本层；文本为空（扫描件）时自动回退到 **DeepSeek OCR**
（`POST https://api.deepseek.com/v1/tools/ocr`），图片则直接走 OCR。

## OCR

DeepSeek OCR 使用配置里的 `deepseek_api_key`，与对话模型分开计费：

- 扫描 PDF：逐页识别后拼成文本，再进入分块/agent 流水线。
- 图片：`png/jpg/jpeg/webp/bmp/tif/tiff/gif`，直接上传识别。
- 文本型 PDF 不走 OCR，省流量也省钱。
- 接口限制：100 MiB、1000 页、总时长 180 秒；每 1000 页 1.5 元。
- 识别结果里的 `<｜ref｜>`/`<｜box｜>` 布局标记会被清洗掉，只保留正文和坐标外的文本。
- 文件会上传给 DeepSeek 做识别，但按官方说明不会存入 Files API，也不会交给对话模型；
  如果对隐私敏感，可以只用文本型 PDF/本地格式。

OCR 文本会有断行、页眉页脚和识别错误；现有提示词只解析完整题，`QuestionDetailJsonParser`
会再做结构校验，尽量把坏题挡在落库前。

## 构建环境

| 组件 | 版本 |
| --- | --- |
| AGP | 9.3.3 |
| Gradle | 9.5.0 |
| Kotlin | 2.2.10（AGP 内置） |
| compileSdk | 37 |
| minSdk / targetSdk | 26 / 33 |
| JDK | 17 |
| ADK | 2.0.0（`core-android` + `integrations-openai-android`） |
| Room | 2.8.4（KSP） |

构建前需要安装 **Android SDK Platform 37** 和 **Build-Tools 36.0.0**。
本仓库当前 `local.properties` 指向工作区内的 `.android-sdk` 副本（沙箱环境无法写系统 SDK），
正常开发时改回系统 SDK 并装好上述两个包即可。

根 `build.gradle` 里 Maven Central 前加了一行阿里云镜像，用于规避当前网络下
`repo.maven.apache.org` 偶发的 TLS 握手失败；网络正常时可以删掉。

```bash
ANDROID_USER_HOME="$PWD/.android-home" GRADLE_USER_HOME="$PWD/.gradle-home" \
  ./gradlew :app:assembleDebug -Pkotlin.compiler.execution.strategy=in-process
```

`-Pkotlin.compiler.execution.strategy=in-process` 只用于无法写 Kotlin daemon 目录的环境；
正常机器不需要。

## 验证状态

- `:app:assembleDebug` 构建通过。
- 使用真实 DeepSeek Key，在 Android 15 模拟器上走完「导入原始文档 → raw_paper_cn.txt」：
  orchestrator 调用 `extract_document → read_text → parse_segment ×3 →
  dedupe_questions → save_paper`，3 段、并发 2，导入成功并落库 **28 题**。
- 对解析结果做了校验：所有选择题答案下标有效、无模板回显、无短残题。
- PDF 文本层抽取链路实测通过（PdfBox）；同一文件转成扫描件后，DeepSeek OCR
  识别 3 页、2599 字；单张扫描图片识别 874 字。OCR/文本抽取结果均进入同一套
  `QuestionDetailJsonParser` 校验。
- 真实跑测中发现并修复了两类问题：`commonAnswer` 被模型写成字符串导致多个分块
  解析失败（已由宽容解析修复）；分块边界产生了一条 body 只有「选项」的伪题
  （已由单题校验丢弃）；选择题漏答案时也会被校验丢弃，避免产出无法判分的题。

## 已知限制

- **targetSdk 暂时保持 33**：`LiveEventBus 1.8.0` 在 targetSdk 34+ 会因
  `RECEIVER_EXPORTED` 校验在启动时崩溃。要升 targetSdk，需要先替换事件总线。
- AI 解析链路仍不处理 docx 内嵌图片；需要图片请走「导入格式化文档」。
- 扫描版 PDF/图片依赖 DeepSeek OCR：需要 `deepseek_api_key`、会按页计费，且受 180 秒/1000 页限制。
- ADK 2.0.0 的 `@Tool` KSP 处理器依赖 KSP 1.9，和 AGP 9 的 KSP 2.x 不兼容；
  orchestrator 的工具是手写的 `FunctionTool` 子类，没有引入处理器。
- 全自主编排比固定流水线多出若干轮模型调用（规划/工具调用），成本和延迟更高；
  当前样本会多出约 4~6 轮 orchestrator 调用。
- `parse_segment` 的 session 是临时的 `InMemorySessionService`，不跨段保留上下文；
  这是有意为之，避免上一段的题目污染下一段。
- `release` 的 R8 压缩尚未验证，开启 `minifyEnabled` 前建议先跑一次 release 安装包。
- Gemini 分支只做了编译验证，未用真实 Key 跑通。
