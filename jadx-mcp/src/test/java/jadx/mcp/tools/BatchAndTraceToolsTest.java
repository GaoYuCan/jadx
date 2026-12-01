package jadx.mcp.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jadx.mcp.JadxSession;
import jadx.mcp.util.ToolException;
import jadx.plugins.input.dex.utils.IDexData;
import jadx.plugins.input.smali.SmaliConvert;
import jadx.plugins.input.smali.SmaliInputOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BatchAndTraceToolsTest {
	private static final Path SMALL_APK = Path.of("../jadx-cli/src/test/resources/samples/small.apk")
			.toAbsolutePath().normalize();

	@TempDir
	Path tempDir;
	private final JadxSession session = new JadxSession();

	@AfterEach
	void closeSession() {
		session.close();
	}

	@Test
	@SuppressWarnings("unchecked")
	void decompileCodeAndXrefsToBatchModeWorkAndHandleInlineErrors() {
		call(new OpenFileTool(session), Map.of("path", SMALL_APK.toString()));

		Map<String, Object> classesResp = call(new ListClassesTool(session),
				Map.of("max_depth", 0, "max_results", 10));
		List<Map<String, Object>> classes = (List<Map<String, Object>>) classesResp.get("classes");
		assertThat(classes).isNotEmpty();
		String firstClass = (String) classes.get(0).get("fqn");

		DecompileCodeTool decompileTool = new DecompileCodeTool(session);
		Map<String, Object> singleItem = call(decompileTool, Map.of("targets", List.of(firstClass)));
		assertThat(singleItem).containsEntry("count", 1).containsEntry("success_count", 1);

		Map<String, Object> batch = call(decompileTool,
				Map.of("targets", List.of(firstClass, "com.does.not.Exist")));
		assertThat(batch).containsEntry("count", 2).containsEntry("success_count", 1).containsEntry("error_count", 1);
		List<Map<String, Object>> items = (List<Map<String, Object>>) batch.get("results");
		assertThat(items.get(0)).containsEntry("target", firstClass).doesNotContainKey("refs");
		assertThat((String) items.get(0).get("code")).isNotBlank();
		assertThat(items.get(1)).containsEntry("error", true);

		assertThatThrownBy(() -> decompileTool.call(Map.of("targets", List.of())))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));
		assertThatThrownBy(() -> decompileTool.call(Map.of()))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));

		List<String> tooMany = new ArrayList<>();
		for (int i = 0; i < 16; i++) {
			tooMany.add(firstClass);
		}
		assertThatThrownBy(() -> decompileTool.call(Map.of("targets", tooMany)))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));

		XrefsToTool xrefsTool = new XrefsToTool(session);
		Map<String, Object> xrefs = call(xrefsTool,
				Map.of("targets", List.of(firstClass, "android.app.Activity#onCreate", ""), "max_results", 10));
		assertThat(xrefs).containsEntry("count", 3);
		List<Map<String, Object>> xrefItems = (List<Map<String, Object>>) xrefs.get("results");
		assertThat(xrefItems.get(0)).containsEntry("target", firstClass).containsEntry("kind", "class");
		assertThat(xrefItems.get(1)).containsEntry("kind", "method");
		assertThat(xrefItems.get(2)).containsEntry("error", true);

		assertThatThrownBy(() -> xrefsTool.call(Map.of("targets", List.of())))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));
		assertThatThrownBy(() -> xrefsTool.call(Map.of()))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));

		List<String> tooManyXrefs = new ArrayList<>();
		for (int i = 0; i < 31; i++) {
			tooManyXrefs.add(firstClass);
		}
		assertThatThrownBy(() -> xrefsTool.call(Map.of("targets", tooManyXrefs)))
				.isInstanceOfSatisfying(
						ToolException.class, e -> assertThat(e.code()).isEqualTo(ToolException.Code.INVALID_ARG));
	}

	@Test
	@SuppressWarnings("unchecked")
	void inlineFqnBatchDecompileAutoXrefsAndTraceCallersWorkAcrossSyntheticDex() throws Exception {
		Path syntheticApk = buildSyntheticApk();
		call(new OpenFileTool(session), Map.of("path", syntheticApk.toString()));

		// 1. Batch decompile with useImports=false emits full FQNs inline in method slices.
		Map<String, Object> dec = call(new DecompileCodeTool(session), Map.of(
				"targets", List.of(
						"com.example.MainActivity#onCreate(Landroid/os/Bundle;)V",
						"com.example.MainActivity#startWorker()V",
						"com.example.Helper#overloaded")));
		assertThat(dec).containsEntry("count", 3).containsEntry("success_count", 2).containsEntry("error_count", 1);
		List<Map<String, Object>> decResults = (List<Map<String, Object>>) dec.get("results");
		String onCreateCode = (String) decResults.get(0).get("code");
		assertThat(onCreateCode)
				.contains("android.os.Bundle")
				.contains("com.example.Helper.middle")
				.doesNotContain("import ");
		String startWorkerCode = (String) decResults.get(1).get("code");
		assertThat(startWorkerCode).contains("new com.example.WorkerTask()");
		assertThat(decResults.get(2)).containsEntry("error", true).containsEntry("code", "AMBIGUOUS");

		// 2. Auto-kind xrefs_to matches overload wildcards and falls back to fields without ':'.
		Map<String, Object> xrefs = call(new XrefsToTool(session), Map.of(
				"targets", List.of("com.example.Helper#overloaded", "com.example.Helper#flag")));
		List<Map<String, Object>> xrefResults = (List<Map<String, Object>>) xrefs.get("results");
		assertThat(xrefResults.get(0)).containsEntry("kind", "method").containsEntry("total", 1);
		assertThat(xrefResults.get(1)).containsEntry("kind", "field").containsEntry("total", 1)
				.containsEntry("op_summary", Map.of("read_count", 0, "write_count", 1, "init_count", 0));

		// 3. trace_callers stops at Activity#onCreate and @JavascriptInterface methods.
		TraceCallersTool traceTool = new TraceCallersTool(session);
		Map<String, Object> directTrace = call(traceTool, Map.of(
				"target", "com.example.Helper#directSink(Ljava/lang/String;)V",
				"max_depth", 4,
				"max_branch", 4,
				"include_snippets", true));
		assertThat(directTrace).containsKeys("target", "tree", "snippets");
		Map<String, Object> directTree = (Map<String, Object>) directTrace.get("tree");
		List<Map<String, Object>> directCallers = (List<Map<String, Object>>) directTree.get("callers");
		assertThat(directCallers).hasSize(2);
		assertThat(directCallers).anySatisfy(caller -> {
			assertThat((String) caller.get("method")).startsWith("com.example.Bridge#jsCall");
			assertThat(caller.get("stop_reason")).isEqualTo("REACHED_ENTRY_OR_CALLBACK");
		});
		assertThat(directCallers).anySatisfy(caller -> {
			assertThat((String) caller.get("method")).startsWith("com.example.Helper#middle");
			List<Map<String, Object>> grandCallers = (List<Map<String, Object>>) caller.get("callers");
			assertThat(grandCallers).singleElement().satisfies(entry -> {
				assertThat((String) entry.get("method")).startsWith("com.example.MainActivity#onCreate");
				assertThat(entry.get("stop_reason")).isEqualTo("REACHED_ENTRY_OR_CALLBACK");
			});
		});

		// 4. trace_callers handles Runnable#run()V break and returns instantiation_sites + snippets.
		Map<String, Object> asyncTrace = call(traceTool, Map.of(
				"target", "com.example.Helper#asyncSink",
				"max_depth", 4,
				"max_branch", 4,
				"include_snippets", true));
		Map<String, Object> asyncTree = (Map<String, Object>) asyncTrace.get("tree");
		List<Map<String, Object>> asyncCallers = (List<Map<String, Object>>) asyncTree.get("callers");
		assertThat(asyncCallers).singleElement().satisfies(runNode -> {
			assertThat((String) runNode.get("method")).isEqualTo("com.example.WorkerTask#run()V");
			assertThat(runNode.get("stop_reason")).isEqualTo("BROKEN_ASYNC_OR_INTERFACE");
			List<Map<String, Object>> sites = (List<Map<String, Object>>) runNode.get("instantiation_sites");
			assertThat(sites).singleElement().satisfies(site -> assertThat((String) site.get("caller_method"))
					.isEqualTo("com.example.MainActivity#startWorker()V"));
		});
		Map<String, Map<String, Object>> snippets = (Map<String, Map<String, Object>>) asyncTrace.get("snippets");
		assertThat(snippets).containsKeys(
				"com.example.Helper#asyncSink(Ljava/lang/String;)V",
				"com.example.WorkerTask#run()V",
				"com.example.MainActivity#startWorker()V");
	}

	private Path buildSyntheticApk() throws IOException {
		List<Path> smaliFiles = List.of(
				writeSmali("MainActivity.smali", """
						.class public Lcom/example/MainActivity;
						.super Landroid/app/Activity;

						.method public constructor <init>()V
						.registers 1
						invoke-direct {p0}, Landroid/app/Activity;-><init>()V
						return-void
						.end method

						.method protected onCreate(Landroid/os/Bundle;)V
						.registers 3
						const-string v0, "ok"
						sput-object v0, Lcom/example/Helper;->flag:Ljava/lang/String;
						invoke-static {v0}, Lcom/example/Helper;->middle(Ljava/lang/String;)V
						invoke-static {v0}, Lcom/example/Helper;->overloaded(Ljava/lang/String;)V
						return-void
						.end method

						.method public startWorker()V
						.registers 2
						new-instance v0, Lcom/example/WorkerTask;
						invoke-direct {v0}, Lcom/example/WorkerTask;-><init>()V
						return-void
						.end method
						"""),
				writeSmali("Helper.smali", """
						.class public Lcom/example/Helper;
						.super Ljava/lang/Object;

						.field public static flag:Ljava/lang/String;

						.method public static directSink(Ljava/lang/String;)V
						.registers 1
						return-void
						.end method

						.method public static asyncSink(Ljava/lang/String;)V
						.registers 1
						return-void
						.end method

						.method public static middle(Ljava/lang/String;)V
						.registers 1
						invoke-static {p0}, Lcom/example/Helper;->directSink(Ljava/lang/String;)V
						return-void
						.end method

						.method public static overloaded(I)V
						.registers 1
						return-void
						.end method

						.method public static overloaded(Ljava/lang/String;)V
						.registers 1
						return-void
						.end method
						"""),
				writeSmali("WorkerTask.smali", """
						.class public Lcom/example/WorkerTask;
						.super Ljava/lang/Object;
						.implements Ljava/lang/Runnable;

						.method public constructor <init>()V
						.registers 1
						invoke-direct {p0}, Ljava/lang/Object;-><init>()V
						return-void
						.end method

						.method public run()V
						.registers 2
						const-string v0, "async"
						invoke-static {v0}, Lcom/example/Helper;->asyncSink(Ljava/lang/String;)V
						return-void
						.end method
						"""),
				writeSmali("Bridge.smali", """
						.class public Lcom/example/Bridge;
						.super Ljava/lang/Object;

						.method public jsCall(Ljava/lang/String;)V
						.registers 2
						.annotation runtime Landroid/webkit/JavascriptInterface;
						.end annotation
						invoke-static {p1}, Lcom/example/Helper;->directSink(Ljava/lang/String;)V
						return-void
						.end method
						"""));

		SmaliConvert convert = new SmaliConvert();
		SmaliInputOptions options = new SmaliInputOptions();
		options.setThreads(1);
		assertThat(convert.execute(smaliFiles, options)).isTrue();
		List<IDexData> dexList = convert.getDexData();
		assertThat(dexList).hasSize(4);

		Path apkPath = tempDir.resolve("synthetic.apk");
		try (ZipFile smallZip = new ZipFile(SMALL_APK.toFile());
				ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(apkPath))) {
			ZipEntry manifest = smallZip.getEntry("AndroidManifest.xml");
			assertThat(manifest).isNotNull();
			out.putNextEntry(new ZipEntry("AndroidManifest.xml"));
			try (InputStream in = smallZip.getInputStream(manifest)) {
				in.transferTo(out);
			}
			out.closeEntry();

			for (int i = 0; i < dexList.size(); i++) {
				String entryName = i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex";
				out.putNextEntry(new ZipEntry(entryName));
				out.write(dexList.get(i).getContent());
				out.closeEntry();
			}
		}
		return apkPath;
	}

	private Path writeSmali(String name, String content) throws IOException {
		Path path = tempDir.resolve(name);
		Files.writeString(path, content);
		return path;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> call(AbstractTool tool, Map<String, Object> args) {
		try {
			return (Map<String, Object>) tool.call(args);
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}
}
