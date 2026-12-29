# okcronet 统一 UploadReader 与上传进度实施规划

基线为 `dev` 分支的 `df19e58d81e264d90b9a7a7e3ed98f8c535f575f`。本文记录实施顺序、目标契约与验收方法。第 7.1 节记录独立原型，第 9 节记录本次实施和验证。

## 1. 要交付的结果

所有带请求体的上传都由 **一个 `ReaderUploadDataProvider`** 对接 Cronet。每种数据源实现内部 `UploadReader`，顶层请求和 Multipart 子项共用读取逻辑。进度只在根 Provider 验收数据时累计一次。现有 Okio 调用方继续实现 `RequestBody.writeTo(BufferedSink)`。

以“文件 + 一次性数据流”的表单为例，服务端连续返回 307、308、200。最终验收要求三次请求体逐字节一致，自定义 Part 的 `writeTo()` 只执行一次，进度能区分三轮上传，结束后文件、管道和回放存储都已释放。

### 1.1 已确定的方向与拟定参数

| 项目 | 本轮实施口径 |
| --- | --- |
| 对外兼容 | 保留现有类、包名、方法签名、默认参数和 Okio 契约。进度采用可选的增量 API |
| 统一范围 | 顶层内存、文件、文件描述符、Form、Multipart、自定义流全部进入同一个 Provider。最终生产路径移除对 `apihelpers.UploadDataProviders.create` 的依赖 |
| 进度 | 按本轮提交给 Cronet 的请求体字节计量。默认 100 ms 合并中间事件，首个有效进度和本轮完成事件及时调度 |
| 现有缓冲策略 | 延续 64 KiB Pipe、Multipart 共享 64 KiB 回放内存、1 MiB 小型自定义请求体可重放边界。三个值用途各异 |
| 待验证的工程参数 | 普通路径文件同时打开上限先取每个 Multipart 8 个。性能回归调查线先取 5%。两者由第 6 阶段实测校准 |
| 后续议题 | 下载适配、Dispatcher 调度、全局 Call 超时策略、限速和单个 Part 的独立进度另行设计 |

### 1.2 当前问题与验证基线

| 位置 | 已观察到的行为 | 这次要建立的约束 |
| --- | --- | --- |
| [UploadDataHelper.kt](../okcronet/src/main/java/okcronet/UploadDataHelper.kt) 与 [http/Util.kt](../okcronet/src/main/java/okcronet/http/Util.kt) | Provider 和执行器分别按请求体类型分派。小定长 Body 在读取线程直接执行用户代码 | 工厂一次确定选型与执行要求。读取端等待用户数据时可超时、可取消 |
| [CallCronetInterceptor.kt](../okcronet/src/main/java/okcronet/CallCronetInterceptor.kt) | 异常清理依赖具体流式 Provider 类型 | 三个入口都遵循明确的资源所有权，启动失败也能释放已接管的资源 |
| [RequestBody.kt](../okcronet/src/main/java/okcronet/http/RequestBody.kt) | PFD 交给上传方托管。检查两个版本的原生实现发现，首次打开通道前关闭存在描述符泄漏风险 | Android 测试覆盖未读、零长度、取消、部分构造失败和重复关闭 |
| [MultipartUploadReader.kt](../okcronet/src/main/java/okcronet/upload/MultipartUploadReader.kt) | 读取文件 A 后以等长 B 原子替换路径。当前顶层文件重传读 A，Multipart 重传读 B | 复用已打开的文件，或在重开时先校验身份。身份变化时禁止静默发送 B |
| [原 StreamingUploadDataProvider 的迁移位置](../okcronet/src/main/java/okcronet/upload/ReaderUploadDataProvider.kt) | 定长流最后一次读取额外分配 1 字节探测。分块流和定长流的计数需求尚未统一 | 可信来源按其边界完成，任意生产者独立验证结束信号，统一累计实际字节 |

在 JDK 17 下使用 Cronet 119.6045.31 和 500.1.0 均复现了两种情况。声明 1 字节的自定义 Body 设置 50 ms 写超时，250 ms 后仍在等，关闭后再等 100 ms 也未释放。文件声明 64 字节后截断为 0，原生 Provider 可以给出 0 字节的定长成功回调。两者都应成为回归用例。

## 2. 目标结构和文件归属

库源码目录为 `okcronet/src/main/java/okcronet/`。新增的读取实现建议放在 `upload/`，全部使用 `internal` 可见性。公开兼容入口保留原位置和 JVM 文件类名。

```mermaid
flowchart TD
    A["CronetClient.newCall → CallCronetInterceptor"] --> F["UploadReaderFactory"]
    B["UrlRequest.Builder.setRequestBody"] --> F
    C["RequestBody.toUploadDataProvider"] --> H["UploadDataHelper"]
    H --> F
    F --> R["根 UploadReader 与执行要求"]
    R --> P["ReaderUploadDataProvider"]
    P --> N["Cronet"]
    P -->|已注册监听| D["合并进度并异步投递"]
```

| 角色 | 从现有代码迁移的职责 |
| --- | --- |
| `UploadDataHelper`、`http/Util.kt` | 保留 `getUploadDataProvider`、`toUploadDataProvider` 和 `setRequestBody` 的调用方式。共用同一创建函数 |
| `UploadReaderFactory` | 负责类型选择、顶层与 Part 的回放策略、固定长度和执行器选择。构造失败时回收本次接管的资源 |
| `ReaderUploadDataProvider` | 从现有流式 Provider 提取 Cronet 回调适配、长度校验、轮次、计数、取消及终态处理 |
| `MemoryUploadReader`、`FileUploadReader` | 从 `MemoryPart`、`FilePart` 提取。顶层与子项复用，同一类型只有一份读取实现 |
| `PipeUploadReader` | 从 `StreamingBodyReader` 提取。隔离用户 `writeTo()`，提供背压、写入异常和超时 |
| `MultipartUploadReader` | 编排分隔符、头部、子项、结尾和嵌套结构。共享文件预算和回放存储 |
| `ReplayUploadReader`、`ReplayStore` | 从 `RecordedPart` 和内嵌存储拆出，负责已消费前缀回放、内存上限、溢写和清理 |
| `UploadProgressDispatcher` | 按需创建。负责节流、合并、回调顺序和取消，计数来源只有根 Provider |

### 2.1 Reader 契约

```kotlin
internal interface UploadReader : Closeable {
    val contentLength: Long

    @Throws(IOException::class)
    fun read(target: ByteBuffer): Int

    @Throws(IOException::class)
    fun rewind()

    @Throws(IOException::class)
    override fun close()
}
```

- `contentLength` 为本次上传确定的非负长度或 `-1L`，多次查询与重传一致。累计量使用 `Long`，单次缓冲区读数使用 `Int`。累加长度时检查溢出。
- 输入缓冲区可从非零 `position` 开始，`limit` 可以小于 `capacity`。有效读取返回正数且等于位置增量，EOF 返回 `-1`。保持原始 `limit`、前缀和尾部哨兵字节。空目标缓冲区明确报错。
- 读取和回退由 Cronet 串行请求。关闭可能与读取、回退、首次打开并发。关闭可重复调用，成功关闭后拒绝新操作。实现需在阻塞点允许取消线程进入。
- Cronet 提供的 ByteBuffer 只在本次读取中有效。回调交付前完成校验和统计，后台写线程、监听任务和回放存储只持有自己的数据。
- `rewind()` 成功时下一次读从头开始。可重放类型支持首次读取前、部分读取后、完成后以及重复回退。一次性顶层流一旦开始消费，按第 3 节的策略决定回退结果。

### 2.2 选型表

| 请求体 | 根 Reader 或组合 | 执行与重传约束 |
| --- | --- | --- |
| `ByteArray`、`String` | Memory | 复用已编码字节，保留 offset、byteCount 和 charset。每次上传持有独立游标 |
| `ByteString` | Memory | 复用可读视图，覆盖分段 ByteString 的分配测试，避免每块重新转换 |
| `FormBody` | Memory | 使用原编码规则生成稳定字节，构建时对字段列表做快照。准备完成后直接读取，测量大表单峰值内存 |
| 普通 `File` | File | 在上传 I/O 执行器读取到 Cronet 缓冲区。按第 3 节管理同一文件通道 |
| 普通可定位 PFD | File | 由上传方接管，回退到文件起点。检查首次读取前关闭、空文件和不可定位描述符 |
| 管道 PFD | Pipe | 未知长度。顶层按一次性流处理，作为 Part 时套用共享回放策略 |
| 任意大小的 `MultipartBody` | Multipart | 统一分段。通过同一工厂递归选择子 Reader，只有根 Provider 向 Cronet 回调 |
| 顶层自定义 Body，定长 1 字节至 1 MiB 且 `isOneShot() == false` | Pipe + 内存回放 | 受控执行一次 `writeTo()`，保留小请求重传能力 |
| 顶层非空自定义 Body，声明一次性、大于 1 MiB 或长度未知 | Pipe | 首读前可以回退，开始消费后回退失败 |
| 自定义 Body 长度为 0 | Memory | 跳过 `writeTo()`，保留 0/0 进度和回退能力。关闭时递归释放包装体持有的 PFD |
| 无 Body | 跳过上传创建 | 保留原请求方法和原有头部处理，进度监听保持静默 |

`RequestBody.isOneShot()` 默认返回 `false`。返回 `true` 表示来源最多消费一次，拦截器应跳过预读，跨 Call 需提供新来源。所有 PFD 均标记一次性，Multipart 将任一 Part 的标记传给上层。同一次上传中的 307、308 由 Reader 的 `rewind()` 决定，普通 PFD 和带回放存储的 Part 仍可重传。303 转为 GET 时释放原上传。

`ForwardingRequestBody` 公开 `delegate` 并转发请求体契约。工厂先尝试直读，再识别 Multipart、零长度和其他自定义流。包装体按自定义流选型，以保留转换、签名或统计等业务行为。改变字节数时应同步覆写 `length()`。

只有准备好的纯内存数据采用直接执行。文件、分段组合、阻塞读取与用户代码由上传执行器处理。内置进度注册保留原始 Body 类型。

## 3. 数据、回退和资源契约

### 3.1 统一 Provider 的读写规则

1. 由拦截器链中最终的 Request 确定请求体和进度配置。创建 Provider 时确定本次长度，核对 [Request.Builder.handleHeader](../okcronet/src/main/java/okcronet/http/Request.kt) 生成的头部。已知长度与实际来源冲突时立即失败，未知长度移除旧 Content-Length 并保留 Content-Type。
2. 每次读取记录起始位置，先校验返回值、位置增量、剩余长度和结束状态，再累计本轮字节。每次操作只选择一种结束方式。捕获 Reader 异常的范围在转发成功回调前结束，避免成功回调抛错后再次回调失败。
3. 定长上传每次成功至少提供 1 字节，调用 `onReadSucceeded(false)`。短读可以继续，过早 EOF、越界、截断和无进展读取按 I/O 错误处理。已知空 Body 的正常路径由零长度完成，意外收到读取时返回明确错误。
4. 分块上传以 `-1L` 报告长度。普通数据块使用 `false`，输入耗尽时仅一次 `onReadSucceeded(true)`，允许空尾块。分块上传也累计进度。
5. 对 Memory、File、已知边界的 Multipart 直接利用长度和分段终止状态。将任意 `writeTo()` 生产者的尾部验证放在 Pipe 内，最后一个固定长度块交付前核实生产者已成功返回且没有多余数据。复用现有缓冲，移除通用的 `ByteBuffer.allocate(1)` 探测。覆盖用户先关闭 sink 再抛错的情况。
6. 回退时先让所有已消费子项恢复原点，再提交新轮次和计数，最后通知 `onRewindSucceeded()`。任一子项回退失败时整次上传失败并统一关闭，回调 `onRewindError()`。本次进度保留在失败轮次。

### 3.2 文件与 PFD

- 顶层普通文件延迟打开，首次需要长度或数据时确认文件存在、可读且长度一致，特别测试缺失文件被 `File.length()` 报为 0 的场景。首次打开后复用同一 FileChannel，重传时校验通道长度并 `position(0)`。到达预期 EOF 后保留可回退能力。
- 普通文件 Part 的预算按根请求分配，所有嵌套 Multipart 共用。初始方案按文件数量选择策略。数量在预算内时保留已打开通道。超过 8 个时，前 7 个按需打开后保留，后续文件共用第 8 个槽位，读完即释放。回退时先释放占用顺序槽的通道，后续按原顺序重开并校验。独立统计回放临时文件的描述符。
- 顺序读取槽首次打开文件时记录已打开描述符的设备号、inode 和长度。重开后在同一个已打开描述符上通过 `Os.fstat` 验证，再读取该描述符。身份变化、长度变化、路径消失或无法确认身份时立即失败。延迟到 read 才发现时走 `onReadError`。Android 测试覆盖真实文件替换，JVM 使用可控文件身份或保持通道的路径。
- 首次打开是路径绑定时点。持有通道可以跨原子替换继续读取 A。设备号与 inode 用于识别重开后的文件，原地等长改写仍可能改变内容。需要严格字节快照的业务应在上传期间冻结输入。重放存储中的一次性前缀按已记录字节重发。
- 普通 PFD 直读时由 FileUploadReader 独占。包装体写入时，普通文件先定位到起点，管道和 socket 顺序读取。锁内交接原 PFD、活动流或通道的关闭权，锁外执行读写和关闭。取消可以唤醒阻塞读，正常写完和取消并发时只关闭一次。
- 预取消、排队超时、执行器拒绝、构造失败和未读关闭均递归遍历 `ForwardingRequestBody.delegate` 与嵌套 Multipart，释放未访问的 PFD。传入的 PFD 和库按路径新开的文件预算分别统计。
- 同一个原始 PFD 供一次消费，Provider 存续期间可以按能力 rewind。克隆 Call 或构造第二个 Provider 时，一次性资源由调用方提供新实例。状态冲突应给出确定错误。

### 3.3 Okio Pipe 与回放

- 生产者与读取任务分别运行。读取端使用现有上传 I/O 执行器，写线程复用独立执行器。保留 Pipe 的背压和显式 flush 后的小块交付。连续读取当前可用的多个 Okio Segment。空闲等待与用户代码执行期间释放状态锁。
- 写超时计量等待下一批数据或生产者结束信号的时长。沿用客户端和扩展各自的配置，0 表示无限等待。超时后记录根因、取消 Pipe、请求中断生产任务并唤醒读取端。测试对中断无响应的用户代码时，验收读取端能退出且迟到写入被拒绝，待用户代码自行退出后核对资源。
- 小型定长自定义 Body 首次读取时通过受控 Pipe 生产，最多保留声明长度的字节。写入完成且校验成功后从内存发出。提前终止、超长、取消和写超时都废弃缓存。保证多次重传只调用一次业务 `writeTo()`。
- 显式一次性顶层自定义流跳过小请求缓存。Multipart 直接写入 Okio 时为每个 Part 单独缓冲，用 `NoCloseSink` 隔离提前关闭，保留 flush 和尾块。Pipe 仍等待整个 `writeTo()` 成功返回才发布 EOF。
- Multipart 的自定义 Part 及管道共用一个按需创建的 ReplayStore。每个 Part 保存全局起点、已记录长度和本轮游标。中途回退先读已记录前缀，再接回同一生产者。只追加新消费的字节。跨 Part、跨缓存阈值反复回退时校验偏移。
- 记录数据累计超过 64 KiB 后迁移到单个临时文件。先解除目录关联再写入。回放使用带位置的读取，保留尾部追加位置。创建、迁移、读写或存储空间不足时按 I/O 错误终止并释放资源。容量评估按所有需记录 Part 的总字节量计算。

### 3.4 取消与关闭

| 时点 | 处理责任 | 验收结果 |
| --- | --- | --- |
| Reader 树创建途中失败 | 工厂回收已接管的文件、PFD、存储 | 原因可追溯，清理其余子项 |
| 注册、build、start 失败或启动前取消 | 创建方负责已创建的 Provider。保留 start 前后两次取消检查 | 未调用 read 也能释放，取消状态胜出后停止继续启动 |
| 阻塞读取中取消 | `RealCall.cancel()` 通知当前上传取消，拦截器失败分支兜底。取消先唤醒 Pipe，再结束在途读取 | 关闭写超时后，首字节等待、满管道和尾部等待均能退出 |
| 读取或回退失败 | Provider 记录首次失败，后续清理异常作为 suppressed 保存 | 在途操作完成一次，回调完成后释放缓冲区引用 |
| 正常 EOF 和重传 | 当前上传保留必要的重传资源，直到 Cronet 关闭 Provider | 307、308 可重复回退，成功读取末块仍可重放 |
| 正常结束、重复关闭、迟到回调 | 统一幂等关闭，按调用实例解除当前上传引用 | 文件描述符、临时文件和写任务可释放，旧回调无法污染下次上传 |

`CallCronetInterceptor` 应保存当前传输实例对应的取消句柄。同步、异步、超时和显式取消都能定位它。用短临界区或原子引用协调注册与取消，按实例身份解除引用，避免旧请求清理掉新请求。取消线程先标记终止、唤醒等待。I/O 清理避免阻塞主线程或超时调度线程。等待中的 Cronet 操作仍须完成其回调，最终释放与正在使用的资源互斥。独立调用 `toUploadDataProvider()` 的调用方负责关闭返回值。

## 4. 上传进度设计

### 4.1 公开入口

在 `Request.Builder` 上提供可选监听。以下为便捷入口的调用方式。

```kotlin
val request = Request.Builder()
    .url(url)
    .post(file.toRequestBody())
    .uploadProgress { uploadedBytes, totalBytes ->
        // totalBytes == -1L 时展示已上传字节数。
    }
    .build()
```

- 便捷入口提供两个 `Long`。需要区分重传时，提供一个可传执行器、最小间隔和事件监听器的详细入口，如 `uploadProgress(executor, intervalMillis, listener)`。详细事件包含 `attempt`、`uploadedBytes`、`totalBytes` 和 `bodyComplete`。便捷入口适配同一事件流。两种入口避免 Lambda 重载歧义，Java 可通过 SAM 调用。
- 将不可变配置保存在请求的内部类型化 tag 或专用字段，Builder 最后一次设置生效，支持移除。复用 Builder 时对可变配置做快照，`newBuilder()` 继承配置。新 Call、clone 和每个新 Provider 拥有独立计数与投递状态。复用同一 Request 发起并行 Call 时，详细监听器同时获得所属 Call，以区分事件来源。回调配置取自拦截器链最终 Request。
- `RequestBody` 自身只负责提供数据。保留现有 `UploadDataHelper.getUploadDataProvider`、`RequestBody.toUploadDataProvider`、`UrlRequest.Builder.setRequestBody` 的签名与默认值。低层入口只有 Body 参数，默认走相同 Provider 的无监听路径。

### 4.2 计数、节流与顺序

| 场景 | 可观测结果 |
| --- | --- |
| 首次上传 | `attempt = 1`。首次有效读取后及时调度，已知长度的一块上传合并为一个最终事件 |
| 正常数据 | 根 Provider 按校验通过的字节增量累加。包含 Multipart 边界、头、空行和所有正文。每个字节在一轮里只统计一次 |
| 已知长度 | `0 ≤ uploadedBytes ≤ totalBytes`，尾部和生产者成功检查后才标记完成 |
| 未知长度 | `totalBytes = -1`。由最终分块确认 `bodyComplete`，即使空尾块导致数量相同也要交付完成状态 |
| 显式空 Body | Cronet 接受长度为 0 且请求启动后，产生一次 `0/0` 完成事件。UI 以完成标志处理，避免除零 |
| 回退成功 | 下一轮 `attempt + 1`，当前计数归零，及时投递重置信号。上一轮积压的普通进度失效。回退失败走错误路径 |
| 取消或失败 | 取消未交付的中间事件，结束后禁止新增通知。已交付的本轮 Body 完成事件只表明供数结束，HTTP 结果以 Call 为准 |
| 业务监听异常或执行器拒绝 | 隔离异常、解除投递占用并关闭本次观察。上传操作按自身结果回调一次 |

1. 在根 Provider 成功路径先更新计数并记录待投递状态，再交还 Cronet 回调。进度对应 Cronet 获取的请求体字节，服务端处理结果由 Response 或失败回调表达。同一 Provider 内只有成功回退改变轮次。拦截器再次执行 `proceed()` 并发起新上传时使用新的传输实例，按同一 Call 的下一轮记录。
2. 每次读取只更新原始数值。没有监听器时跳过时钟读取、事件分配和任务投递。默认间隔按单调时钟计算，普通事件取窗口内最新值。首个有效进度、回退重置和本轮完成可提前调度。
3. 每个上传最多一个待执行的分发任务，串行消费合并后的进度。间隔为 0 时跳过时间筛选，若消费者落后仍合并中间值。采用轮次和终态校验，合并同一轮中间更新。重置、已确认的完成按顺序处理。成功关闭时保留最后的完成通知。回退与取消竞态通过轮次或代次隔离。
4. 便捷入口默认通过异步分发器投递到 Android 主线程。详细入口允许业务指定 Executor，间隔参数须大于等于 0，0 表示按读取事件通知。用户回调在上传读取、Cronet 网络线程和持锁区之外执行。对直接执行器也先经过异步分发。完成快照在响应交付前产生，跨线程实际执行顺序以接收方调度为准。
5. 可注入单调时钟和可手动推进的执行器。单元测试覆盖同一时间连续更新、慢监听、重入取消、末块与节流窗口相撞、已关闭后执行排队任务等情况。

**验收示例**。一个总长度 1000 字节的请求首轮读出 400 字节后触发回退，第二轮完整提交后又收到一次保留请求体的重定向。详细监听器应能观察到以下顺序。表中省略可合并的中间事件。

| 轮次 | 已提交字节 | 本轮完成 | 触发点 |
| --- | ---: | --- | --- |
| 1 | 400 | 否 | 第一次有效读取 |
| 2 | 0 | 否 | 首次 rewind 成功 |
| 2 | 1000 | 是 | 已有前缀和后续数据完成交付 |
| 3 | 0 | 否 | 第二次 rewind 成功 |
| 3 | 1000 | 是 | 第三轮完整交付 |

## 5. 实施顺序与提交边界

按以下顺序开展。每个阶段单独提交并运行相关测试，新增回归用例先在基线验证能捕获问题，再随修复提交。阶段 1 至 4 可短期保留尚未迁移的旧类型分支，切换以请求类型为单位。每个 Provider 在创建时确定完整路径，同一次上传和重传始终复用该实例。

### 阶段 0 · 固定对照与回归样本

- [x] 以 `df19e58` 生成 Release AAR、公开 Kotlin/Java API 清单和同条件性能记录。归档运行环境、设备、Cronet 依赖和实际内核版本。
- [x] 保留现有 15 个 JVM、3 个 Android 上传用例。增加独立构造的 multipart 期望字节、定长和分块样本及可控阻塞生产者。基线失败用例记录实际触发条件。
- [x] 将临时工程验证过的 307 → 308 → 200、首字节取消和性能对照整理成可重复的测试方案。验收时使用固定种子、文件大小和缓冲区，记录校验值。

**阶段验收**

能重现现有基线、定位既有缺陷，并区分功能测试、设备测试和性能测量。

### 阶段 1 · 建立唯一 Provider 和读取契约

- [x] 在 `upload/` 中提取 `UploadReader` 和 `ReaderUploadDataProvider`。先接管现有 Streaming 路径。工厂一次返回读取实现及执行要求。
- [x] 调整 `UploadDataHelper` 和两个扩展入口，共用创建逻辑。拦截器接入统一的失败释放和取消句柄，覆盖 Provider 创建、注册、build、start、首字节等待和终态回调。
- [x] 统一定长、分块、EOF、空体、回退和在途取消契约。进度所需的计数先在内部建立，验证 64 位计数边界。

**阶段验收**

原有流式上传和两条取消测试通过。同步异常、迟到 close、重复 close 均只有一个对应操作结果。所有测试可在超时上界内结束。

### 阶段 2 · 迁移直接读取的内存、表单、文件和 PFD

- [x] 从 Multipart 子实现提取 Memory 和 File Reader，共用游标、切片、文件打开、长度一致性与关闭逻辑。固定表单编码输入，避免 Builder 复用改变已构建请求内容。
- [x] 先迁移字节数组、字符串和 ByteString，再迁移 Form、File、常规 PFD。准备数据发生在直接读取之前。文件按已打开通道读取，复用同一个缓冲区，回退重置位置。
- [x] 分别核对 `getLength()`、实际头、收到的字节和 rewind。覆盖未打开 PFD、空文件、截断和原子替换。测量单文件与内存路径的每块额外分配、读取次数和工作线程数。

**阶段验收**

原生简单类型路径可从工厂中删除。普通文件、内存各自实现一次，正常读取期间只使用既有的 Cronet 目标缓冲区及必要视图。用第 7 节的方法对照基线和迁移后的实现。

### 阶段 3 · 收敛自定义 Body、超时和回放

- [x] 提取 `PipeUploadReader`、`ReplayUploadReader` 与 `ReplayStore`。使用同一套受控写入流程，按来源选择内存回放、共享存储回放或一次性消费。
- [x] 顶层自定义 Body 全部迁入可取消路径，旧内存转换器只在尚未切换的小型 Multipart 过渡路径使用。保留小型定长请求体大小检查、首次写入异常和重复重传语义。
- [x] 在 `execute()` 和 `enqueue()` 下验证 1 字节慢流、满管道、写超时为 0 的主动取消，以及四路阻塞后第五路恢复。对异常与超时核对原始 cause。

**阶段验收**

受控生产者只运行一次，取消唤醒双方，小型请求可重传，大型顶层自定义流继续使用有界内存。固定长度写少、写多和末次 flush 后异常都能正确失败。

### 阶段 4 · 统一全部 Multipart 和回收旧分支

- [x] 使所有大小的 Multipart 进入同一个组合 Reader。复用 [MultipartBody.writeParts](../okcronet/src/main/java/okcronet/http/MultipartBody.kt) 编码头部和边界，嵌套结构共享预算与回放存储。
- [x] 实现第 3 节的文件保持与重开校验，补足原子替换及文件数量边界回归。多文件、重复回退和部分失败后核查所有资源。
- [x] 删除旧 Provider、重复的 Part 数据源实现及按 Body 类型二次判断执行器的代码。生产模块只有一个自研 UploadDataProvider 子类，所有入口都创建它。

**阶段验收**

小型、大型、嵌套、未知长度 Multipart 都与独立期望报文一致。连续重定向通过，重放时使用原文件或显式报告来源变化。可在此处单独验证纯重构的 API 和性能。

### 阶段 5 · Request 进度与业务接入

- [x] 增加可选的 Request 监听配置和合并分发器，按第 4 节完成首尾事件、重传轮次、并发隔离和终态处理。
- [x] 验证 `Request.newBuilder()`、Builder 复用、仅改 Header 的拦截器、同一 Request 多次 newCall 和 clone 的配置传递。通过公开入口调用时保证计数器按请求隔离。
- [x] 给出 Kotlin 与 Java 调用样例，更新 [中文说明](../README_CN.md) 与 [英文说明](../README.md)。说明进度单位、未知长度、重置、回调线程及完成语义。示例日志避免再次消费一次性 Body。

**阶段验收**

所有类型的业务方都用相同写法注册进度。关闭监听时没有进度任务，慢监听器不会占满上传执行器。API 对照仅出现已列明的可选新增项。

### 阶段 6 · 发布前验收

- [x] 复跑双版本 JVM 测试、Android 文件与网络测试、构建、Lint、公开 API 和性能矩阵。保存版本、设备、测试报告与样本分布。
- [x] 对每个阶段的已知复现点核对“基线触发 → 新版通过”。对异常场景检查请求结果、字节一致性、线程和资源回收。
- [x] 检查生产模块的类与导入，确认旧的原生分派、重复计数与同步自定义转换路径已退出。若需要性能基线，使用基线产物或测试工程中的对照实现。

**阶段验收**

第 6、7 节的功能、兼容、资源和性能证据齐全。标明实际设备和协议，明确记录仍需补测的环境。

## 6. 测试计划

测试目录沿用项目约定，JVM 放在 `app/src/test/java/io/github/limuyang2/okcronet/`，Android 放在对应的 `app/src/androidTest/`。优先通过现有公开入口驱动真实 Provider。内部时钟、资源故障注入等仅在确有需要时放入库模块测试，避免为测试扩大生产 API。

| 测试组 | 关键输入与断言 |
| --- | --- |
| [UploadReaderFactoryTest](../okcronet/src/test/java/okcronet/upload/UploadReaderFactoryTest.kt) | 显式一次性与默认语义分别覆盖 0、1、1 MiB、1 MiB + 1、未知长度。验证包装转换、长度校验、写入异常和跨 64 KiB 的部分回放 |
| [ExecuteAsyncTest](../okcronet-coroutines/src/test/java/okcronet/coroutines/ExecuteAsyncTest.kt) | 独立模块通过 `enqueue()` 等待响应，覆盖预取消、排队取消、超时、迟到回调和恢复调度前取消。未交付的响应体由取消回调关闭，返回后由调用方关闭 |
| [UploadDataProviderTest](../app/src/test/java/io/github/limuyang2/okcronet/UploadDataProviderTest.kt) | 长度 0、1、8191、8192、8193、64 KiB ± 1、1 MiB ± 1、跨 2 GiB 的模拟累计。检查非零 position、受限 limit、切片、中文、不同字符集、输入稳定、短读与 EOF |
| 文件与重传 | 在首读前、部分读取后、完整读取后、连续两次 rewind 验证。分别覆盖文件缺失、截断、增长、A 原子替换成等长 B。保留通道应读 A，已释放通道应拒绝身份变化 |
| Multipart 与 Replay | 固定 boundary 的独立报文样本、嵌套、空 Part、头部转义、混合来源、未知总长度。先在缓存内回退，再跨阈值回退，再读完整体。验证 `writeTo()` 次数、回放偏移和临时文件清理 |
| [UploadCancellationTest](../app/src/test/java/io/github/limuyang2/okcronet/UploadCancellationTest.kt) | 同步和异步分别覆盖创建失败、启动前取消、正在等首字节、正在等尾部、Pipe 写满、回退中取消、重复 close。使用闩锁证明已进入等待，所有等待带测试超时 |
| [FileDescriptorUploadTest](../app/src/androidTest/java/io/github/limuyang2/okcronet/FileDescriptorUploadTest.kt) | 真实文件、管道、未读关闭、零长度、未 start、初始化中断、小 Multipart 的 PFD、7/8/9 和大量文件、嵌套预算。检查原描述符失效与文件峰值 |
| [UploadProgressTest](../okcronet/src/test/java/okcronet/upload/UploadProgressTest.kt) | 假时钟与可控队列验证首尾、100 ms 窗口、无监听、接近同时完成和取消、慢监听、拒绝执行、监听异常、重入取消及 clone 隔离。多次重传按轮次验证单调性 |
| [UploadRedirectTest](../app/src/uploadTest/kotlin/io/github/limuyang2/okcronet/UploadRedirectTest.kt) | 真实 Cronet 对本机服务发送 POST，连续 307、308、200。同步与异步各跑固定长度、分块、普通文件、一次性 Part。逐轮校验方法、头部、收到的字节与进度。测试专用回环设置只应用于测试环境 |

**兼容性与执行命令**

```bash
./gradlew :okcronet:assembleDebug :okcronet:assembleRelease :okcronet-coroutines:assembleDebug :okcronet-coroutines:assembleRelease :app:assembleDebug
./gradlew :app:testDebugUnitTest --tests '*Upload*Test' --rerun
./gradlew :app:testDebugUnitTest --rerun :okcronet:testDebugUnitTest --rerun :okcronet-coroutines:testDebugUnitTest --rerun
./gradlew :app:connectedDebugAndroidTest -PuploadLoopbackTests=true --rerun
./gradlew :okcronet:lintDebug :okcronet-coroutines:lintDebug :app:lintDebug
```

- 使用 JDK 21，库编译 SDK 34、示例 37，库最低 API 21、示例最低 API 24。核对 API 21 至 23 时使用兼容宿主或相应静态检查，单独列出覆盖情况。
- 默认 Gradle 测试使用工程的 500.1.0。另用隔离的测试运行时单独装载 `cronet-api:119.6045.31` 的类运行同一批 JVM 用例，检查实际类来源及重复依赖。设备测试使用匹配版本的运行时，分开记录 API 测试与完整内核结果。
- 通过测试 XML 核对具体套件、运行数、跳过数和错误数。既有 15 + 3 个上传用例为起点，示例测试单列。核对 Lint 相对基线的新增项。
- 比较两个 Release AAR 的公开类、构造器、字段、泛型签名、JVM 名称、扩展函数所在类、Kotlin 元数据和默认参数桥接。用基线编译过的消费端运行新版，并对 Kotlin、Java 样例重新编译。

## 7. 性能验证与回退

### 7.1 原型数据如何使用

前期独立工程在 Android 16 模拟器、Cronet 500.1.0、HTTP 回环下对比了简单 Reader 原型和 Cronet 专用 Provider。每组预热 4 轮、轮换顺序测量 21 轮，统计请求开始至响应读完的中位耗时，服务端校验 CRC32。

- 4 MiB 文件，关闭进度时专用 Provider 为 81.78 ms，Reader 原型为 80.25 ms。Reader 按 100 ms 合并通知时为 80.76 ms，每块通知时为 104.00 ms。
- 4 MiB 内存数据，关闭进度时专用 Provider 为 6.32 ms，Reader 原型为 6.45 ms。Reader 合并通知时为 6.82 ms，每块通知时为 9.78 ms。
- 这些数字用于选择对照方法和通知频率。完整生产实现、文件校验、回放、慢监听、真机和 HTTP/3 需要各自的测量结果。

### 7.2 重构后的验收方法

1. 对照 `df19e58` 与候选提交，锁定设备、编译模式、Cronet 实现、文件内容、Executor 和测试端点。记录温度、前后台状态、实际协议、每次读块大小和总字节。交替运行并保留原始结果。
2. 样本覆盖内存 4 MiB、文件 4/16/64 MiB、多文件 Multipart、小表单、自定义定长与未知长度流。分别测试单请求和并发 4 请求。独立做 8/16/32/64 KiB 目标缓冲区的 Provider 读测试。
3. 覆盖关闭进度、仅计数、默认 100 ms 合并、每块通知四组。以关闭进度的基线与候选比较架构成本，再比较同一候选开启进度的额外成本。检查首尾及时性、投递总数和峰值积压。
4. 记录中位数、P95、CPU、每块分配、GC、读调用数、线程等待、峰值 FD、临时文件占用及取消释放耗时。短耗时场景同时看绝对毫秒差和分布。真实网络用可控服务端，记录协商协议和服务端字节校验。
5. 关闭进度时，同条件下文件或内存路径中位耗时稳定回退超过 5% 时，先复测并排查分配、额外拷贝和线程切换。该数值是调查线。结合绝对差、运行波动和 P95 判断是否放行。进度成本独立列项，禁止把逐块投递作为默认行为。

**回退原则**

按阶段提交，问题定位到具体数据源或进度功能。进度问题可单独回退第 5 阶段。数据源在迁移阶段可暂时保留该类型原分派，先保住已修复的资源、取消与重传行为。若完整测量证实某路径持续退化，携带复现样本评审例外方案。已发出首字节的请求只允许沿当前 Provider 的 rewind 契约继续，避免隐式重复提交。

## 8. 完成检查

- [x] 生产代码中所有带 Body 的入口进入同一 Provider，顶层和 Part 复用 Reader。普通文件和内存上传没有额外生产线程。
- [x] 旧公开 API 兼容，业务通过 Request 订阅进度，保留既有 Okio 包装能力。每轮有清晰的进度与完成边界。
- [x] 已复现的短文件、路径替换、小 Body 超时、启动前资源、取消等待及重放场景都有可重复回归测试。
- [x] 通过双版本 JVM、Android 模拟器、真实重定向、文件预算、并发取消和 API 对比，结果见第 9 节。
- [ ] 补充真机 HTTP/3 与最低 API 运行时验证，持续跟踪大文件尾部延迟。
- [x] 文档列明配置、默认值、线程、一次性数据源与临时存储成本。变更记录能追溯到相应阶段的提交与测试结果。

参考契约可从 Android Developers 的 `org.chromium.net.UploadDataProvider`、`UploadDataSink`、`android.system.Os.fstat` 与 `StructStat` 查阅。交付时同时核对项目实际引入的 119.6045.31 和 500.1.0 AAR。

## 9. 实施与验证记录

### 9.1 代码与复测入口

- `f7f968e` 提取统一 Provider 和流式读取契约，`13cff40` 复用内存与文件 Reader，`090777e` 接入小请求超时与回放，`d4d6beb` 统一 Multipart 和数据源选型，`94441ad` 增加进度 API、示例、设备测试及边界回归。
- [UploadReaderFactory](../okcronet/src/main/java/okcronet/upload/UploadReaderFactory.kt) 统一创建 Provider。[ReaderUploadDataProvider](../okcronet/src/main/java/okcronet/upload/ReaderUploadDataProvider.kt) 处理读、回退、计数和关闭。[UploadProgressDispatcher](../okcronet/src/main/java/okcronet/upload/UploadProgressDispatcher.kt) 实现主线程便捷回调、自定义执行器和事件合并。
- JDK 17 构建库 Debug、Release 及示例 Debug 成功。库和示例 Lint 分别为 0 错误、1 和 6 条基线警告。Release AAR 公开签名差异为新增进度接口，旧的三参数内部 `@JvmSynthetic setRequestBody` 辅助方法随重复分派移除。用基线和新版分别编译 Java、Kotlin 消费端，四组均能在新版运行。
- 上传 JVM 测试共 34 个，含 20 个 Provider、5 个请求取消、9 个内部进度测试。独立装载 Cronet 119.6045.31 和 500.1.0 各通过 34 个。基线上的 1 字节阻塞、Multipart 等长文件替换回归样本均先复现失败，再通过。
- Android 16 Pixel Tablet 模拟器使用 arm64，实测内核 119.0.6045.31 和 155.0.8059.16。两个版本各通过 7 个 PFD/文件测试和 4 个本机 HTTP 测试，另有 1 个示例测试。旧版通过临时 Gradle 初始化脚本替换示例依赖为 119 的 api、common、embedded 三件套，并为此次构建指定 `-Pandroid.uniquePackageNames=false` 兼容其同名命名空间。
- `-PuploadLoopbackTests=true` 仅为测试构建开启回环套件及 127.0.0.1 明文访问。覆盖同步与异步 307 → 308 → 200，逐轮检查字节和进度，包含未知长度、一次性 Part、空体、clone 和等待首字节时取消。常规构建使用默认网络策略。
- 7、8、9、48 个文件的请求分别观察到 7、8、8、8 个库打开的路径文件，关闭后归零。超过预算的顺序槽在重开时拒绝同路径的替换文件。

### 9.2 本轮性能记录

参见[上传与下载性能归档](performance/2026-12-28/README.md)，包含版本日志参考文案、逐轮样本及复测结果。

同一 Android 16 模拟器和 Cronet 500.1.0，库 Release 字节码加载进隔离的 Debug 宿主。服务端在模拟器本机通过 HTTP 接收并校验 CRC32。下表为关闭进度的中位数，单位 ms。并发列计量四个请求全部完成的耗时。先分组测量基线和候选，再复测波动较大的样本。候选全矩阵采于最后一次空体通知时序调整前。

| 样本 | 基线单路 | 候选单路 | 基线四路 | 候选四路 |
| --- | ---: | ---: | ---: | ---: |
| 内存 4 MiB | 7.85 | 7.74 | 50.99 | 42.17 |
| 文件 4 MiB | 81.80 | 79.18 | 130.95 | 131.25 |
| 文件 16 MiB | 308.26 | 342.55 | 491.58 | 498.82 |
| 文件 64 MiB | 1244.39 | 1211.92 | 2122.66 | 1889.50 |
| 双文件 Multipart 8 MiB | 163.16 | 152.12 | 258.87 | 243.98 |
| 自定义定长 4 MiB | 96.32 | 89.88 | 159.72 | 135.83 |
| 自定义分块 4 MiB | 114.27 | 107.79 | 202.39 | 166.41 |
| 小表单 | 3.67 | 3.57 | 10.22 | 7.96 |

- 首轮预热 3 次。4 MiB 内存和文件单路各 21 次，其他单路 6 次。四路各 4 次，64 MiB 四路 2 次。64 MiB 文件单路 P95 从 1247.85 到 1681.12 ms，样本量有限。
- 16 MiB 文件单路首轮超过调查线。独立复测每组 21 次，基线中位数和 P95 为 311.21 / 378.60 ms，候选为 324.82 / 456.58 ms，最终 `94441ad` 为 308.36 / 322.89 ms。中位数回退未稳定复现，尾延迟保留为真机复测项。
- 4 MiB 文件默认 100 ms 进度为 80.45 ms，间隔 0 为 113.08 ms。对应内存数据为 8.51 和 11.72 ms。间隔 0 仍合并积压的中间进度。
- JDK 17 的 16 MiB Provider 单独测试用 8、16、32、64 KiB 目标缓冲区，文件与内存均分别读取 2048、1024、512、256 次，读取线程在计量循环内的额外分配中位数均为 0 字节。该值只覆盖 JVM 读取循环。
- 本轮结果覆盖 Android 16 回环和 JVM。待补测真机 HTTP/3、API 21 至 23 运行时、持续并发下的 GC 与磁盘峰值。
