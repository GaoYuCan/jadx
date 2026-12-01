package jadx.mcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema.JsonSchema;

import jadx.mcp.JadxSession;
import jadx.mcp.dex.DexProject;
import jadx.mcp.dex.DexXrefs;
import jadx.mcp.util.SchemaBuilder;
import jadx.mcp.util.ToolException;

/**
 * Searches DEX instructions for references to a batch of symbols (1 to 30 targets via
 * {@code targets}).
 */
public final class XrefsToTool extends AbstractTool {
	private static final int MAX_BATCH_TARGETS = 30;

	public XrefsToTool(JadxSession session) {
		super(session);
	}

	@Override
	public String name() {
		return "xrefs_to";
	}

	@Override
	public String description() {
		return "Find DEX instructions that reference classes, methods, or fields in a single call (batch mode via "
				+ "`targets`, 1 to 30 items; pass a 1-element array e.g. `[\"com.foo.A\"]` for a single symbol, or "
				+ "multiple items to batch). "
				+ "Both app and external symbols are accepted. Formats: `'com.foo.A'` (class), `'com.foo.A#bar'` or "
				+ "`'com.foo.A#bar(I)V'` (method; matches all overloads when JVM descriptor is omitted), and "
				+ "`'com.foo.A#value:I'` or `'com.foo.A#value'` (field). When optional `kind` is omitted, the symbol "
				+ "kind is auto-inferred per target. Returns `{ count, results }` with caller methods, bytecode "
				+ "offsets, and field read/write/init `op_locations` + `op_summary` (malformed items fail inline inside "
				+ "`results`).";
	}

	@Override
	public JsonSchema schema() {
		return SchemaBuilder.object()
				.stringArray("targets",
						"Required list of 1 to 30 symbol FQNs (pass a 1-element array for a single query). Formats: "
								+ "'com.foo.A' (class), 'com.foo.A#bar' / 'com.foo.A#bar(I)V' (method), or "
								+ "'com.foo.A#value:I' / 'com.foo.A#value' (field).",
						true)
				.enumString("kind",
						"Optional symbol kind override ('class', 'method', 'field') applied to all items in `targets`. "
								+ "When omitted, kind is inferred per target.",
						false, "class", "method", "field")
				.integer("max_results", "Max use-sites to return per target. Default 100.", false)
				.build();
	}

	@Override
	protected Object call(Map<String, Object> args) {
		List<String> targets = optStringList(args, "targets");
		if (targets == null || targets.isEmpty()) {
			throw ToolException.invalidArg(
					"targets", "must be a non-empty array of 1 to " + MAX_BATCH_TARGETS + " targets");
		}
		if (targets.size() > MAX_BATCH_TARGETS) {
			throw ToolException.invalidArg("targets", "at most " + MAX_BATCH_TARGETS + " targets per call");
		}
		String explicitKind = optString(args, "kind");
		if (explicitKind != null && !explicitKind.equals("class") && !explicitKind.equals("method")
				&& !explicitKind.equals("field")) {
			throw ToolException.invalidArg("kind", "must be one of class | method | field");
		}
		int maxPerTarget = Math.max(1, optInt(args, "max_results", 100));

		return session.read(project -> {
			List<Map<String, Object>> results = new ArrayList<>(targets.size());
			for (String raw : targets) {
				String target = raw == null ? "" : raw.trim();
				if (target.isEmpty()) {
					results.add(Map.of("target", String.valueOf(raw), "error", true, "code",
							ToolException.Code.INVALID_ARG.name(), "message", "empty target"));
					continue;
				}
				try {
					Map<String, Object> res = explicitKind != null
							? lookupWithExplicitKind(project, target, explicitKind, maxPerTarget)
							: lookupAuto(project, target, maxPerTarget);
					results.add(res);
				} catch (ToolException e) {
					Map<String, Object> err = new LinkedHashMap<>();
					err.put("target", target);
					err.put("error", true);
					err.put("code", e.code().name());
					err.put("message", e.getMessage());
					results.add(err);
				}
			}
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("count", results.size());
			body.put("results", results);
			return body;
		});
	}

	private static Map<String, Object> lookupWithExplicitKind(
			DexProject project, String target, String kind, int maxResults) {
		if ("method".equals(kind)) {
			int hash = target.indexOf('#');
			if (hash > 0 && hash < target.length() - 1) {
				String owner = target.substring(0, hash);
				String member = target.substring(hash + 1);
				if (member.indexOf('(') < 0) {
					return DexXrefs.searchMethodAnyOverload(project, owner, member, null, maxResults);
				}
			}
		}
		return DexXrefs.search(project, target, kind, maxResults);
	}

	private static Map<String, Object> lookupAuto(DexProject project, String target, int maxResults) {
		int hash = target.indexOf('#');
		if (hash < 0) {
			return DexXrefs.search(project, target, "class", maxResults);
		}
		if (hash == 0 || hash == target.length() - 1) {
			throw ToolException.invalidArg("targets", "member target must use Class#member syntax: " + target);
		}
		String owner = target.substring(0, hash);
		String member = target.substring(hash + 1);
		if (member.contains(":")) {
			return DexXrefs.search(project, target, "field", maxResults);
		}
		if (member.indexOf('(') >= 0) {
			return DexXrefs.search(project, target, "method", maxResults);
		}
		// Prefer all method overloads when neither '(' nor ':' is present; fall back to field if matched.
		Map<String, Object> methodRes = DexXrefs.searchMethodAnyOverload(project, owner, member, null, maxResults);
		int methodTotal = ((Number) methodRes.getOrDefault("total", 0)).intValue();
		if (methodTotal > 0) {
			return methodRes;
		}
		Map<String, Object> fieldRes = DexXrefs.search(project, target, "field", maxResults);
		int fieldTotal = ((Number) fieldRes.getOrDefault("total", 0)).intValue();
		if (fieldTotal > 0 || hasFieldNamed(project, owner, member)) {
			return fieldRes;
		}
		return methodRes;
	}

	private static boolean hasFieldNamed(DexProject project, String owner, String fieldName) {
		DexProject.ClassEntry entry = project.classes().get(owner);
		if (entry == null) {
			return false;
		}
		final boolean[] found = { false };
		entry.data().visitFieldsAndMethods(field -> {
			if (fieldName.equals(field.getName())) {
				found[0] = true;
			}
		}, m -> {
		});
		return found[0];
	}
}
