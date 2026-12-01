package jadx.mcp.tools;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import io.modelcontextprotocol.spec.McpSchema.JsonSchema;

import jadx.api.plugins.input.data.IMethodRef;
import jadx.api.plugins.input.data.annotations.IAnnotation;
import jadx.api.plugins.input.data.attributes.IJadxAttribute;
import jadx.api.plugins.input.data.attributes.types.AnnotationsAttr;
import jadx.mcp.JadxSession;
import jadx.mcp.dex.DexProject;
import jadx.mcp.dex.DexProject.ClassEntry;
import jadx.mcp.dex.DexSymbolSearch;
import jadx.mcp.dex.DexXrefs;
import jadx.mcp.util.SchemaBuilder;
import jadx.mcp.util.ToolException;

/**
 * {@code trace_callers} tool: walks callers upward from a target method along DEX cross-references
 * and stops at Android entry/callback methods, high-fanout utilities, or async/interface boundaries
 * with instantiation hints and optional decompiled snippets.
 */
public final class TraceCallersTool extends AbstractTool {
	private static final int MAX_DEPTH_LIMIT = 10;
	private static final int MAX_BRANCH_LIMIT = 10;
	private static final int MAX_SNIPPETS = 12;

	private static final Map<String, List<Pattern>> LIFECYCLE_ENTRY_METHODS_BY_TYPE = Map.ofEntries(
			entryPatterns("android.app.Activity",
					"onCreate(Landroid/os/Bundle;)V",
					"onCreate(Landroid/os/Bundle;Landroid/os/PersistableBundle;)V",
					"onNewIntent(Landroid/content/Intent;)V",
					"onStart()V",
					"onResume()V",
					"onActivityResult(IILandroid/content/Intent;)V",
					"onRequestPermissionsResult(I[Ljava/lang/String;[I)V"),
			entryPatterns("androidx.activity.ComponentActivity",
					"onCreate(Landroid/os/Bundle;)V",
					"onCreate(Landroid/os/Bundle;Landroid/os/PersistableBundle;)V",
					"onNewIntent(Landroid/content/Intent;)V",
					"onStart()V",
					"onResume()V",
					"onActivityResult(IILandroid/content/Intent;)V",
					"onRequestPermissionsResult(I[Ljava/lang/String;[I)V"),
			entryPatterns("androidx.fragment.app.FragmentActivity",
					"onCreate(Landroid/os/Bundle;)V",
					"onNewIntent(Landroid/content/Intent;)V",
					"onStart()V",
					"onResume()V",
					"onActivityResult(IILandroid/content/Intent;)V",
					"onRequestPermissionsResult(I[Ljava/lang/String;[I)V"),
			entryPatterns("androidx.appcompat.app.AppCompatActivity",
					"onCreate(Landroid/os/Bundle;)V",
					"onNewIntent(Landroid/content/Intent;)V",
					"onStart()V",
					"onResume()V",
					"onActivityResult(IILandroid/content/Intent;)V",
					"onRequestPermissionsResult(I[Ljava/lang/String;[I)V"),
			entryPatterns("android.app.Fragment",
					"onCreate(Landroid/os/Bundle;)V",
					"onCreateView(Landroid/view/LayoutInflater;Landroid/view/ViewGroup;Landroid/os/Bundle;)Landroid/view/View;",
					"onViewCreated(Landroid/view/View;Landroid/os/Bundle;)V",
					"onActivityResult(IILandroid/content/Intent;)V"),
			entryPatterns("androidx.fragment.app.Fragment",
					"onCreate(Landroid/os/Bundle;)V",
					"onCreateView(Landroid/view/LayoutInflater;Landroid/view/ViewGroup;Landroid/os/Bundle;)Landroid/view/View;",
					"onViewCreated(Landroid/view/View;Landroid/os/Bundle;)V",
					"onActivityResult(IILandroid/content/Intent;)V"),
			entryPatterns("android.app.Service",
					"onCreate()V",
					"onStartCommand(Landroid/content/Intent;II)I",
					"onBind(Landroid/content/Intent;)Landroid/os/IBinder;",
					"onRebind(Landroid/content/Intent;)V",
					"onUnbind(Landroid/content/Intent;)Z"),
			entryPatterns("android.app.IntentService",
					"onCreate()V",
					"onStartCommand(Landroid/content/Intent;II)I",
					"onBind(Landroid/content/Intent;)Landroid/os/IBinder;",
					"onHandleIntent(Landroid/content/Intent;)V"),
			entryPatterns("androidx.core.app.JobIntentService",
					"onHandleWork(Landroid/content/Intent;)V"),
			entryPatterns("android.app.job.JobService",
					"onStartJob(Landroid/app/job/JobParameters;)Z",
					"onStopJob(Landroid/app/job/JobParameters;)Z"),
			entryPatterns("android.content.BroadcastReceiver",
					"onReceive(Landroid/content/Context;Landroid/content/Intent;)V"),
			entryPatterns("android.content.ContentProvider",
					"onCreate()Z",
					"query(*",
					"insert(*",
					"bulkInsert(Landroid/net/Uri;[Landroid/content/ContentValues;)I",
					"update(*",
					"delete(*",
					"call(*",
					"openFile(*",
					"openAssetFile(*",
					"openTypedAssetFile(*",
					"getType(Landroid/net/Uri;)Ljava/lang/String;"),
			entryPatterns("android.app.Application",
					"onCreate()V",
					"attachBaseContext(Landroid/content/Context;)V"),
			entryPatterns("android.os.Binder",
					"onTransact(ILandroid/os/Parcel;Landroid/os/Parcel;I)Z"),
			entryPatterns("fi.iki.elonen.NanoHTTPD",
					"serve(*"),
			entryPatterns("com.google.firebase.messaging.FirebaseMessagingService",
					"onMessageReceived(*",
					"onNewToken(Ljava/lang/String;)V"));

	private static final Map<String, List<Pattern>> ASYNC_CALLBACK_METHODS_BY_TYPE = Map.ofEntries(
			entryPatterns("java.lang.Runnable", "run()V"),
			entryPatterns("java.util.concurrent.Callable", "call()*"),
			entryPatterns("android.os.Handler", "handleMessage(Landroid/os/Message;)V"),
			entryPatterns("android.os.Handler$Callback", "handleMessage(Landroid/os/Message;)Z"),
			entryPatterns("android.os.AsyncTask", "doInBackground(*", "onPostExecute(*"),
			entryPatterns("android.view.View$OnClickListener", "onClick(Landroid/view/View;)V"),
			entryPatterns("android.widget.AdapterView$OnItemClickListener", "onItemClick(*"),
			entryPatterns("android.view.View$OnLongClickListener", "onLongClick(Landroid/view/View;)Z"),
			entryPatterns("android.webkit.WebViewClient",
					"shouldOverrideUrlLoading(*",
					"onPageFinished(*",
					"onLoadResource(*",
					"shouldInterceptRequest(*"),
			entryPatterns("android.webkit.WebChromeClient",
					"onJsAlert(*",
					"onJsConfirm(*",
					"onJsPrompt(*",
					"onConsoleMessage(*"),
			entryPatterns("androidx.lifecycle.Observer", "onChanged(*"),
			entryPatterns("java.util.function.Consumer", "accept(*"),
			entryPatterns("java.util.function.Function", "apply(*"),
			entryPatterns("kotlin.jvm.functions.Function0", "invoke(*"),
			entryPatterns("kotlin.jvm.functions.Function1", "invoke(*"),
			entryPatterns("kotlin.jvm.functions.Function2", "invoke(*"),
			entryPatterns("retrofit2.Callback", "onResponse(*", "onFailure(*"),
			entryPatterns("okhttp3.Callback", "onResponse(*", "onFailure(*"));

	public TraceCallersTool(JadxSession session) {
		super(session);
	}

	@Override
	public String name() {
		return "trace_callers";
	}

	@Override
	public String description() {
		return "Walk callers upward from a target method along DEX cross-references up to `max_depth` while branching "
				+ "factor stays within `max_branch`. Stops cleanly at Android entry/callback methods, high-fanout "
				+ "utilities, or async/interface breaks (returning class instantiation xrefs for "
				+ "Runnable/Handler/listeners).";
	}

	@Override
	public JsonSchema schema() {
		return SchemaBuilder.object()
				.string("target", "Method FQN: 'com.foo.A#bar' or 'com.foo.A#bar(I)V'.", true)
				.integer("max_depth", "Maximum upward hops (1..10). Default 5.", false)
				.integer("max_branch", "Stop expanding a node if callers exceed this count (1..10). Default 4.", false)
				.bool("include_snippets", "Decompile key methods encountered along the trace (up to 12). Default true.",
						false)
				.build();
	}

	@Override
	protected Object call(Map<String, Object> args) {
		Target parsed = TargetParser.parse(requireString(args, "target"));
		if (!parsed.isMethod()) {
			throw ToolException.invalidArg("target", "must be a method target like 'com.foo.A#bar(I)V'");
		}
		int maxDepth = Math.max(1, Math.min(MAX_DEPTH_LIMIT, optInt(args, "max_depth", 5)));
		int maxBranch = Math.max(1, Math.min(MAX_BRANCH_LIMIT, optInt(args, "max_branch", 4)));
		boolean includeSnippets = optBool(args, "include_snippets", true);

		Map<String, Object> traceBody = session.read(project -> {
			Target resolved = resolveMethodTarget(project, parsed);
			Set<String> snippetTargets = new LinkedHashSet<>();
			snippetTargets.add(resolved.toString());

			Set<String> activePath = new HashSet<>();
			Map<String, Object> rootNode = walkUp(project, resolved.classFqn(), resolved.memberName(),
					resolved.memberDescriptor(), 0, maxDepth, maxBranch, activePath, snippetTargets);

			Map<String, Object> res = new LinkedHashMap<>();
			res.put("target", resolved.toString());
			res.put("max_depth", maxDepth);
			res.put("max_branch", maxBranch);
			res.put("tree", rootNode);
			res.put("snippet_targets", new ArrayList<>(snippetTargets));
			return res;
		});

		if (includeSnippets) {
			@SuppressWarnings("unchecked")
			List<String> snippetTargets = (List<String>) traceBody.remove("snippet_targets");
			List<String> capped = snippetTargets.stream().limit(MAX_SNIPPETS).toList();
			Map<String, Map<String, Object>> snippets = decompileSnippets(capped);
			traceBody.put("snippets", snippets);
		} else {
			traceBody.remove("snippet_targets");
		}
		return traceBody;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> walkUp(DexProject project, String classFqn, String methodName,
			@Nullable String descriptor, int depth, int maxDepth, int maxBranch, Set<String> activePath,
			Set<String> snippetTargets) {
		String methodId = classFqn + "#" + methodName + (descriptor != null ? descriptor : "");
		Map<String, Object> node = new LinkedHashMap<>();
		node.put("method", methodId);
		node.put("depth", depth);

		if (depth > 0 && isEntryOrCallback(project, classFqn, methodName, descriptor)) {
			node.put("stop_reason", "REACHED_ENTRY_OR_CALLBACK");
			snippetTargets.add(methodId);
			return node;
		}
		if (!activePath.add(methodId)) {
			node.put("stop_reason", "RECURSIVE_CYCLE");
			return node;
		}

		try {
			Map<String, Object> xrefs =
					DexXrefs.searchMethodAnyOverload(project, classFqn, methodName, descriptor, maxBranch + 2);
			int total = ((Number) xrefs.getOrDefault("total", 0)).intValue();
			List<Map<String, Object>> uses = (List<Map<String, Object>>) xrefs.get("uses");

			if (total == 0 || uses == null || uses.isEmpty()) {
				if (isAsyncOrCallbackBreak(project, classFqn, methodName, descriptor)) {
					node.put("stop_reason", "BROKEN_ASYNC_OR_INTERFACE");
					List<Map<String, Object>> inst = findInstantiationSites(project, classFqn, snippetTargets);
					node.put("instantiation_sites", inst);
				} else {
					node.put("stop_reason", "NO_DIRECT_CALLERS");
				}
				snippetTargets.add(methodId);
				return node;
			}

			if (total > maxBranch) {
				node.put("stop_reason", "HIGH_FANOUT");
				node.put("total_callers", total);
				List<String> samples = new ArrayList<>();
				for (int i = 0; i < Math.min(maxBranch, uses.size()); i++) {
					Map<String, Object> u = uses.get(i);
					String sampleId = u.get("in_class") + "#" + u.get("in_method") + u.get("in_method_descriptor");
					samples.add(sampleId);
					snippetTargets.add(sampleId);
				}
				node.put("sample_callers", samples);
				snippetTargets.add(methodId);
				return node;
			}

			if (depth >= maxDepth) {
				node.put("stop_reason", "MAX_DEPTH");
				node.put("total_callers", total);
				List<String> nextCallers = new ArrayList<>();
				for (Map<String, Object> u : uses) {
					String cid = u.get("in_class") + "#" + u.get("in_method") + u.get("in_method_descriptor");
					nextCallers.add(cid);
					snippetTargets.add(cid);
				}
				node.put("next_callers", nextCallers);
				snippetTargets.add(methodId);
				return node;
			}

			List<Map<String, Object>> callerNodes = new ArrayList<>(uses.size());
			for (Map<String, Object> u : uses) {
				String cCls = (String) u.get("in_class");
				String cMth = (String) u.get("in_method");
				String cDesc = (String) u.get("in_method_descriptor");
				snippetTargets.add(cCls + "#" + cMth + cDesc);
				callerNodes.add(walkUp(project, cCls, cMth, cDesc, depth + 1, maxDepth, maxBranch,
						activePath, snippetTargets));
			}
			node.put("callers", callerNodes);
			return node;
		} finally {
			activePath.remove(methodId);
		}
	}

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> findInstantiationSites(
			DexProject project, String classFqn, Set<String> snippetTargets) {
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			Map<String, Object> refs = DexXrefs.searchMethodAnyOverload(project, classFqn, "<init>", null, 8);
			List<Map<String, Object>> uses = (List<Map<String, Object>>) refs.get("uses");
			if (uses == null || uses.isEmpty()) {
				refs = DexXrefs.search(project, classFqn, "class", 8);
				uses = (List<Map<String, Object>>) refs.get("uses");
			}
			if (uses != null) {
				for (Map<String, Object> u : uses) {
					String cid = u.get("in_class") + "#" + u.get("in_method") + u.get("in_method_descriptor");
					out.add(Map.of("caller_method", cid, "insn_offsets", u.get("insn_offsets")));
					snippetTargets.add(cid);
				}
			}
		} catch (RuntimeException ignore) {
			// ignore lookup failure for external types
		}
		return out;
	}

	private Map<String, Map<String, Object>> decompileSnippets(List<String> methodIds) {
		if (methodIds.isEmpty()) {
			return Map.of();
		}
		List<Target> parsedTargets = new ArrayList<>(methodIds.size());
		for (String id : methodIds) {
			try {
				parsedTargets.add(TargetParser.parse(id));
			} catch (ToolException ignore) {
				// skip malformed target
			}
		}
		return session.withDecompiler(project -> {
			Set<String> scope = new LinkedHashSet<>();
			for (Target t : parsedTargets) {
				if (project.classes().containsKey(t.classFqn())) {
					scope.add(t.classFqn());
				}
			}
			return scope;
		}, decompiler -> {
			Map<String, Map<String, Object>> map = new LinkedHashMap<>();
			for (Target t : parsedTargets) {
				try {
					Map<String, Object> dec = DecompileCodeTool.decompileOne(decompiler, t, true, false);
					map.put(t.toString(), Map.of("first_line", dec.get("first_line"), "code", dec.get("code")));
				} catch (RuntimeException ignore) {
					// skip unavailable methods
				}
			}
			return map;
		});
	}

	private static Target resolveMethodTarget(DexProject project, Target parsed) {
		if (parsed.memberDescriptor() != null) {
			return parsed;
		}
		ClassEntry entry = project.classes().get(parsed.classFqn());
		if (entry == null) {
			return parsed;
		}
		List<String> matches = new ArrayList<>();
		entry.data().visitFieldsAndMethods(f -> {
		}, m -> {
			IMethodRef ref = m.getMethodRef();
			ref.load();
			if (parsed.memberName().equals(ref.getName())) {
				matches.add(DexSymbolSearch.descriptor(ref));
			}
		});
		if (matches.isEmpty()) {
			throw ToolException.notFound("method", parsed.toString());
		}
		if (matches.size() == 1) {
			return Target.ofMethod(parsed.classFqn(), parsed.memberName(), matches.get(0));
		}
		throw ToolException.ambiguous("method", parsed.toString(), Map.of("descriptors", matches));
	}

	private static boolean isEntryOrCallback(
			DexProject project, String classFqn, String methodName, @Nullable String descriptor) {
		String methodSig = methodName + (descriptor != null ? descriptor : "");
		if (matchesTypedMethod(project, classFqn, methodSig, LIFECYCLE_ENTRY_METHODS_BY_TYPE)) {
			return true;
		}
		if ("onTransact".equals(methodName) || classFqn.endsWith("$Stub")) {
			return true;
		}
		ClassEntry entry = project.classes().get(classFqn);
		if (entry == null) {
			return false;
		}
		final boolean[] hasJsAnnotation = { false };
		entry.data().visitFieldsAndMethods(f -> {
		}, m -> {
			if (hasJsAnnotation[0]) {
				return;
			}
			IMethodRef ref = m.getMethodRef();
			ref.load();
			if (!methodName.equals(ref.getName())) {
				return;
			}
			if (descriptor != null && !descriptor.equals(DexSymbolSearch.descriptor(ref))) {
				return;
			}
			for (IJadxAttribute attr : m.getAttributes()) {
				if (attr instanceof AnnotationsAttr aa) {
					for (IAnnotation ann : aa.getAll()) {
						String annCls = DexProject.dotName(ann.getAnnotationClass());
						if ("android.webkit.JavascriptInterface".equals(annCls)) {
							hasJsAnnotation[0] = true;
							return;
						}
					}
				}
			}
		});
		return hasJsAnnotation[0];
	}

	private static boolean isAsyncOrCallbackBreak(
			DexProject project, String classFqn, String methodName, @Nullable String descriptor) {
		String methodSig = methodName + (descriptor != null ? descriptor : "");
		if (matchesTypedMethod(project, classFqn, methodSig, ASYNC_CALLBACK_METHODS_BY_TYPE)) {
			return true;
		}
		if (classFqn.contains("$")) {
			return true;
		}
		ClassEntry entry = project.classes().get(classFqn);
		return entry != null && !entry.interfaces().isEmpty();
	}

	private static boolean matchesTypedMethod(DexProject project, String classFqn, String methodSig,
			Map<String, List<Pattern>> methodsBySuperType) {
		for (Map.Entry<String, List<Pattern>> entry : methodsBySuperType.entrySet()) {
			if (!isSubtypeOf(project, classFqn, entry.getKey())) {
				continue;
			}
			for (Pattern p : entry.getValue()) {
				if (p.matcher(methodSig).matches()) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isSubtypeOf(DexProject project, String className, String targetSuper) {
		if (className == null || targetSuper == null) {
			return false;
		}
		if (className.equals(targetSuper)) {
			return true;
		}
		Set<String> visited = new LinkedHashSet<>();
		Deque<String> queue = new ArrayDeque<>();
		queue.add(className);
		visited.add(className);
		while (!queue.isEmpty()) {
			String cur = queue.poll();
			ClassEntry entry = project.classes().get(cur);
			if (entry == null) {
				continue;
			}
			if (entry.superClass() != null) {
				if (entry.superClass().equals(targetSuper)) {
					return true;
				}
				if (visited.add(entry.superClass())) {
					queue.add(entry.superClass());
				}
			}
			for (String iface : entry.interfaces()) {
				if (iface.equals(targetSuper)) {
					return true;
				}
				if (visited.add(iface)) {
					queue.add(iface);
				}
			}
		}
		return false;
	}

	private static Map.Entry<String, List<Pattern>> entryPatterns(String typeFqn, String... specs) {
		List<Pattern> patterns = new ArrayList<>(specs.length);
		for (String spec : specs) {
			patterns.add(compileWildcardPattern(spec));
		}
		return Map.entry(typeFqn, List.copyOf(patterns));
	}

	private static Pattern compileWildcardPattern(String spec) {
		StringBuilder sb = new StringBuilder(spec.length() + 16);
		for (int i = 0; i < spec.length(); i++) {
			char c = spec.charAt(i);
			switch (c) {
				case '*' -> sb.append(".*");
				case '?' -> sb.append('.');
				case '\\', '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|' -> sb.append('\\').append(c);
				default -> sb.append(c);
			}
		}
		return Pattern.compile(sb.toString());
	}
}
