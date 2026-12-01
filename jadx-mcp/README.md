# jadx-mcp

`jadx-mcp` 是基于 jadx 的 MCP 工具，它把包结构浏览、类成员查询、符号搜索、字符串搜索、反编译、反汇编、交叉引用和资源解码封装成可调用工具，供模型按需读取分析结果。

## 适合做什么

- **逆向分析**：快速梳理 APK / DEX 的包结构、类关系、调用关系和关键字符串，按需反编译目标类或方法，适合分析业务逻辑、协议实现、加固壳外层逻辑和第三方 SDK 行为。
- **Android 应用漏洞挖掘**：定位 WebView JS Bridge、导出组件、硬编码密钥、敏感接口、加密/签名逻辑、IPC 调用链等风险点，并通过字节码交叉引用定位调用方。

## 构建

`jadx-mcp` 需要 JDK 17+。这是 MCP Java SDK 的要求；jadx 其他模块仍按项目原有要求构建。

```bash
./gradlew :jadx-mcp:shadowJar
```

构建产物：

```text
jadx-mcp/build/libs/jadx-mcp-dev-all.jar
```

## Stdio

默认使用 stdio。在 MCP 客户端配置中加入一个本地 server。下面以 Cursor 的 `~/.cursor/mcp.json` 为例。

```json
{
  "mcpServers": {
    "jadx": {
      "command": "/abs/path/to/jadx/jadx-mcp/bin/jadx-mcp.sh"
    }
  }
}
```

## Streamable HTTP

使用以下命令启动 Streamable HTTP endpoint：

```bash
jadx-mcp/bin/jadx-mcp.sh \
  --transport streamable-http \
  --http-host 127.0.0.1 \
  --http-port 8080 \
  --http-path /mcp
```

客户端连接：

```text
http://127.0.0.1:8080/mcp
```

支持 URL 型 MCP 配置的客户端可直接填写：

```json
{
  "mcpServers": {
    "jadx": {
      "url": "http://127.0.0.1:8080/mcp"
    }
  }
}
```

HTTP 参数：

| 参数 | 默认值 | 用途 |
| --- | --- | --- |
| `--transport` | `stdio` | 设为 `streamable-http` 启用 HTTP。 |
| `--http-host` | `127.0.0.1` | HTTP 监听地址。 |
| `--http-port` | `8080` | HTTP 监听端口；`0` 表示使用临时端口。 |
| `--http-path` | `/mcp` | MCP endpoint 路径。 |
| `--http-allowed-host` | 当前监听地址 | 额外允许的 `Host`，可重复传入。 |
| `--http-allowed-origin` | 当前监听地址 | 额外允许的 `Origin`，可重复传入。 |

默认只监听本机并校验 `Host`/`Origin`。监听所有网卡时必须显式提供允许的 Host，例如：

```bash
jadx-mcp/bin/jadx-mcp.sh \
  --transport streamable-http \
  --http-host 0.0.0.0 \
  --http-allowed-host 'mcp.example.com:*' \
  --http-allowed-origin 'https://client.example.com'
```

服务本身不提供 TLS 或身份认证；需要跨主机访问时应放在带认证的反向代理后。所有 HTTP client session 共享同一个当前 JADX 项目，任一客户端调用 `open_file` 或 `close_file` 都会改变该共享项目。

## 超长结果

`jadx-mcp` 通过 stdio 或 Streamable HTTP 暴露 MCP 工具。为了避免大类源码、大 XML 或大搜索结果撑爆 MCP 客户端上下文，工具结果序列化后超过 50000 字符时，不会把完整 JSON 直接返回；服务器会把完整结果写入本机临时目录，并在 tool call 返回中给出：

- `output_truncated=true`
- `output_file=/path/to/jadx-mcp-*.json`
- `preview`

模型或外部 agent 可以直接读取 `output_file` 获取完整 JSON。默认目录是系统临时目录下的 `jadx-mcp-output-<pid>`，进程退出时会尝试清理。触发落盘的阈值固定为 50000 字符，返回中的预览长度固定为 8000 字符。

## 工具列表

### 会话管理

| 工具 | 用途 |
| --- | --- |
| `open_file` | 按文件内容打开 APK 或 DEX。传入 `path` 即可；同一文件已加载时直接返回。 |
| `close_file` | 关闭当前项目并释放缓存。重复调用也是安全的。 |
| `current_project` | 返回当前是否已加载项目，以及输入文件的绝对路径、文件名、扩展名、大小和最后修改时间。 |
| `run_script` | 使用脚本路径或内联脚本文本执行 `.jadx.kts`。用 `class_fqns` 指定脚本可访问的类。 |

### 浏览与导航

| 工具 | 用途 |
| --- | --- |
| `list_classes` | 浏览包树。不传参返回顶层包；传 `package_prefix` 返回直接子包和直接类；`max_depth=0` 递归展开整个子树。 |
| `class_members` | 查看一个类的方法和字段，包含 descriptor、类型和访问标志。它不做反编译，是观察类 API 形状的便宜入口。 |
| `list_resources` | 枚举资源和 zip 条目，可按 `type`、`path_prefix`、`path_glob` 过滤。只返回元数据，不解码内容。 |

### 反编译与反汇编

| 工具 | 用途 |
| --- | --- |
| `decompile_code` | 批量反编译 1–15 个类或方法（通过 `targets` 数组，单目标传 1 元数组，多个目标复用同一局部反编译器上下文），直接生成带内联完整类名（FQN、`useImports=false`）的 Java 伪代码。支持 `line_numbers`（默认 `true`）与 `include_variables=true`（附带变量表）。单个目标失败会在 `results` 内联返回而不中断整批。 |
| `disassemble` | 反汇编一个类或一个方法为 smali。 |
| `decompile_xml` | 按资源路径解码 Android XML 或文本资源。 |

`decompile_code` 直接输出带完整 FQN 的伪代码，`search_code` 返回 Smali 行号，`xrefs_to` 返回字节码偏移。

### 搜索与分析

| 工具 | 用途 |
| --- | --- |
| `search_symbol` | 按符号表搜索类、方法、字段。支持名称、正则、大小写、包前缀、注解、父类、接口、访问标志等过滤；不反编译。 |
| `search_strings` | 在 dex 字符串常量、final 字段 encoded values、注解参数中搜索字符串；不反编译。 |
| `search_code` | 按 `query` 全文搜索 Smali。 |
| `search_resource` | 在解码后的文本资源中搜索，支持正则、忽略大小写、路径前缀和 glob。 |
| `xrefs_to` | 批量查询 DEX 指令中对 1–30 个类、方法或字段的引用（通过 `targets` 数组与每个 `DexProject` 缓存的倒排索引），省略 `kind` 时按符号语法自动推断类型；方法不带 JVM 描述符时自动匹配全部同名重载（含外部类如 `android.content.Context#startActivity`）。 |
| `trace_callers` | 从目标方法沿 `xrefs_to` 向上追溯调用树（`max_depth`、`max_branch`）。遇到 Android 组件生命周期/`@JavascriptInterface`/`Binder.onTransact` 停止并标记；遇到高扇出工具方法停止并给出样板调用方；遇到 `Runnable`/`Handler`/Listener 等异步或接口断链时自动补充 `<init>`/类实例化位置，并可选一次批量反编译沿途源码片段（最多 12 个）。 |

## 字节码优先的默认设置

jadx-mcp 会关闭一组“让源码更好看但会改写符号结构”的 jadx 选项。目标是让工具输出尽量贴近 dex 中真实存在的类、方法和字段，避免后续 `xrefs_to` 或 `search_symbol` 查不到模型刚刚看到的符号。

命名相关：

| 设置 | 原因 |
| --- | --- |
| `useImports=false` | 禁用文件顶部 `import` 折叠，在反编译伪代码中直接输出完整类名（FQN），切片到方法体也无歧义，无需额外的 `resolve_ref` 往返。 |
| `deobfuscationOn=false` | 不生成 dex 中不存在的去混淆别名。 |
| `useSourceNameAsClassNameAlias=NEVER` | 不用 `SourceFile` 推导类名别名。 |
| `renameCaseSensitive=false` / `renameValid=false` / `renamePrintable=false` | 不为了 Java 源码合法性改写标识符，保持与字节码符号一致。 |

结构相关：

| 设置 | 原因 |
| --- | --- |
| `moveInnerClasses=false` | 保留 `Outer$Inner` 形式，方便与 smali 和 xref 对齐。 |
| `inlineMethods=false` | 被内联的方法会失去声明位点。 |
| `inlineAnonymousClasses=false` | 匿名类不被折进外层方法，保留单独的类定义。 |
| `replaceConsts=false` | 保留 `R.id.foo` 这类字段读取，不把它折成字面值。 |

Kotlin metadata / source debug extension 插件仍可恢复 Kotlin 源码名，因为这些名字来自 APK 中的编译器元数据，不是猜测。
