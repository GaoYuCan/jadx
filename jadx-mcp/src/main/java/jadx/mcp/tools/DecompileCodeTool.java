package jadx.mcp.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.modelcontextprotocol.spec.McpSchema.JsonSchema;

import jadx.api.ICodeInfo;
import jadx.api.JadxDecompiler;
import jadx.api.JavaClass;
import jadx.api.JavaMethod;
import jadx.api.metadata.ICodeAnnotation;
import jadx.api.metadata.ICodeNodeRef;
import jadx.api.metadata.annotations.NodeDeclareRef;
import jadx.api.utils.CodeUtils;
import jadx.core.dex.nodes.MethodNode;
import jadx.mcp.JadxSession;
import jadx.mcp.format.LineNumberPrefixer;
import jadx.mcp.format.VariableEntry;
import jadx.mcp.format.VariableTableBuilder;
import jadx.mcp.util.SchemaBuilder;
import jadx.mcp.util.ToolException;

/**
 * {@code decompile_code} tool: batch-decompiles 1 to 15 classes or methods to Java pseudo-code
 * with inline full class names (FQNs) in a single pass, returning code slices and optional variable
 * sidecars.
 */
public final class DecompileCodeTool extends AbstractTool {
	private static final int MAX_BATCH_TARGETS = 15;

	public DecompileCodeTool(JadxSession session) {
		super(session);
	}

	@Override
	public String name() {
		return "decompile_code";
	}

	@Override
	public String description() {
		return "Decompile 1 to 15 classes or methods to Java pseudo-code in a single call (batch mode via `targets`; "
				+ "pass a 1-element array `[\"com.foo.A\"]` for a single target, or multiple targets to share one "
				+ "decompiler pass and save round-trips). Each item uses `'com.foo.A'` for a class or "
				+ "`'com.foo.A#bar'` / `'com.foo.A#bar(I)V'` for a method (descriptor optional; ambiguous overloads "
				+ "report an inline AMBIGUOUS error listing all candidates). Errors on individual items are reported "
				+ "inline inside `results` (`error: true`) without failing the rest of the batch. "
				+ "Returns `{ count, success_count, error_count, results }` with inline full class names (FQNs) "
				+ "directly inside the pseudo-code and an optional fixed-width line-number gutter. Line numbers always "
				+ "refer to the full Java class. Set `include_variables=true` to include variable names, types, and "
				+ "locations.";
	}

	@Override
	public JsonSchema schema() {
		return SchemaBuilder.object()
				.stringArray("targets",
						"Required list of 1 to 15 FQN targets to decompile (pass a 1-element array for a single "
								+ "class/method, e.g. ['com.foo.A'] or ['com.foo.A#bar(I)V']).",
						true)
				.bool("line_numbers", "Add a line-number gutter to each item's `code`. Default true.", false)
				.bool("include_variables",
						"Include variable metadata in a `variables` sidecar for each item. Default false.", false)
				.build();
	}

	@Override
	protected Object call(Map<String, Object> args) {
		List<String> rawTargets = optStringList(args, "targets");
		if (rawTargets == null || rawTargets.isEmpty()) {
			throw ToolException.invalidArg(
					"targets", "must be a non-empty array of 1 to " + MAX_BATCH_TARGETS + " target strings");
		}
		if (rawTargets.size() > MAX_BATCH_TARGETS) {
			throw ToolException.invalidArg("targets", "at most " + MAX_BATCH_TARGETS + " targets per call");
		}

		boolean lineNumbers = optBool(args, "line_numbers", true);
		boolean includeVariables = optBool(args, "include_variables", false);
		return callBatch(rawTargets, lineNumbers, includeVariables);
	}

	private Map<String, Object> callBatch(List<String> rawTargets, boolean lineNumbers, boolean includeVariables) {
		List<ParsedEntry> parsed = new ArrayList<>(rawTargets.size());
		for (String raw : rawTargets) {
			try {
				parsed.add(new ParsedEntry(raw, TargetParser.parse(raw), null));
			} catch (ToolException e) {
				parsed.add(new ParsedEntry(raw, null, e));
			}
		}

		return session.withDecompiler(project -> {
			Set<String> scope = new LinkedHashSet<>();
			for (ParsedEntry pe : parsed) {
				if (pe.target != null && project.classes().containsKey(pe.target.classFqn())) {
					scope.add(pe.target.classFqn());
				}
			}
			return scope;
		}, decompiler -> {
			List<Map<String, Object>> results = new ArrayList<>(parsed.size());
			int successCount = 0;
			int errorCount = 0;
			for (ParsedEntry pe : parsed) {
				if (pe.parseError != null) {
					results.add(batchErrorRow(pe.raw, pe.parseError));
					errorCount++;
					continue;
				}
				try {
					Map<String, Object> item = decompileOne(decompiler, pe.target, lineNumbers, includeVariables);
					item.put("target", pe.raw);
					results.add(item);
					successCount++;
				} catch (ToolException e) {
					results.add(batchErrorRow(pe.raw, e));
					errorCount++;
				} catch (Throwable t) {
					results.add(Map.of("target", pe.raw, "error", true, "code", "INTERNAL", "message",
							t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
					errorCount++;
				}
			}
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("count", results.size());
			body.put("success_count", successCount);
			body.put("error_count", errorCount);
			body.put("results", results);
			return body;
		});
	}

	private static Map<String, Object> batchErrorRow(String rawTarget, ToolException e) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("target", rawTarget);
		row.put("error", true);
		row.put("code", e.code().name());
		row.put("message", e.getMessage());
		if (e.details() != null && !e.details().isEmpty()) {
			row.put("details", e.details());
		}
		return row;
	}

	private record ParsedEntry(String raw, Target target, ToolException parseError) {
	}

	/**
	 * Decompile and slice a single class or method on an already-loaded local decompiler instance.
	 */
	public static Map<String, Object> decompileOne(
			JadxDecompiler decompiler, Target target, boolean lineNumbers, boolean includeVariables) {
		JavaClass javaClass = TargetResolver.resolveClass(decompiler, target.classFqn());
		ICodeInfo codeInfo = javaClass.getCodeInfo();
		String classCode = codeInfo.getCodeStr();

		// figure out which slice to return (whole class or method-only)
		Slice slice;
		if (target.isClass()) {
			slice = new Slice("class", null, classCode, 1);
		} else {
			JavaMethod method = TargetResolver.resolveMethod(decompiler, target);
			slice = sliceMethod(javaClass, method, codeInfo, classCode);
		}

		List<VariableEntry> sliceVariables = List.of();
		if (includeVariables) {
			List<VariableEntry> allVariables = VariableTableBuilder.build(decompiler, javaClass);
			if (target.isClass()) {
				sliceVariables = allVariables;
			} else {
				int endLine = slice.firstLine + countLines(slice.rawCode) - 1;
				sliceVariables = new ArrayList<>();
				for (VariableEntry variable : allVariables) {
					if (variable.line() >= slice.firstLine && variable.line() <= endLine) {
						sliceVariables.add(variable);
					}
				}
			}
		}

		// shape the rendered code
		String code = slice.rawCode;
		if (lineNumbers) {
			if (slice.firstLine == 1) {
				code = LineNumberPrefixer.prefix(code);
			} else {
				code = renumberPrefix(code, slice.firstLine);
			}
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("class_fqn", javaClass.getFullName());
		result.put("scope", slice.scope);
		if (slice.methodDescriptor != null) {
			result.put("method_descriptor", slice.methodDescriptor);
		}
		result.put("first_line", slice.firstLine);
		result.put("code", code);
		if (includeVariables) {
			result.put("variables", variablesAsMaps(sliceVariables));
		}
		return result;
	}

	// ---------- internal helpers ----------

	private static List<Map<String, Object>> variablesAsMaps(List<VariableEntry> variables) {
		List<Map<String, Object>> out = new ArrayList<>(variables.size());
		for (VariableEntry variable : variables) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("variable_id", variable.variableId());
			row.put("name", variable.name());
			row.put("type", variable.type());
			row.put("line", variable.line());
			row.put("col", variable.col());
			row.put("method_target", variable.methodTarget());
			out.add(row);
		}
		return out;
	}

	private static Slice sliceMethod(JavaClass javaClass, JavaMethod method, ICodeInfo codeInfo, String classCode) {
		MethodNode mthNode = method.getMethodNode();
		int startInClass = methodStartInClass(mthNode, codeInfo);
		int endInClass = CodeUtils.getMethodEnd(mthNode, codeInfo);
		if (startInClass < 0 || endInClass < 0 || endInClass < startInClass) {
			throw new ToolException(ToolException.Code.INTERNAL,
					"Could not slice method body for " + javaClass.getFullName() + "#" + method.getName()
							+ " (no metadata)");
		}
		// extend end to the end of its line so the enclosing closing brace is included
		int lineEnd = CodeUtils.getLineEndForPos(classCode, endInClass);
		String body = classCode.substring(startInClass, lineEnd);
		int firstLine = lineNumberAt(classCode, startInClass);
		String shortId = mthNode.getMethodInfo().getShortId();
		String descriptor = shortId.substring(shortId.indexOf('('));
		return new Slice("method", descriptor, body, firstLine);
	}

	private static int methodStartInClass(MethodNode mth, ICodeInfo codeInfo) {
		int defPos = mth.getDefPosition();
		if (defPos <= 0) {
			return -1;
		}
		// walk up annotations to find the enclosing DECLARATION for this method (covers
		// comments/annotations)
		ICodeAnnotation start = codeInfo.getCodeMetadata().searchUp(defPos - 1, (pos, ann) -> {
			if (ann.getAnnType() == ICodeAnnotation.AnnType.DECLARATION) {
				ICodeNodeRef inner = ((NodeDeclareRef) ann).getNode();
				if (inner == mth) {
					return ann;
				}
			}
			return null;
		});
		if (start instanceof NodeDeclareRef ref) {
			return ref.getDefPos();
		}
		return defPos;
	}

	private static int lineNumberAt(String code, int pos) {
		int line = 1;
		for (int i = 0; i < pos && i < code.length(); i++) {
			if (code.charAt(i) == '\n') {
				line++;
			}
		}
		return line;
	}

	private static int countLines(String code) {
		int n = 1;
		for (int i = 0; i < code.length(); i++) {
			if (code.charAt(i) == '\n') {
				n++;
			}
		}
		return n;
	}

	private static String renumberPrefix(String code, int firstLine) {
		// re-implements LineNumberPrefixer.prefix() but starts numbering at `firstLine`
		int totalLines = countLines(code);
		int width = Math.max(2, Integer.toString(firstLine + totalLines - 1).length());
		StringBuilder out = new StringBuilder(code.length() + totalLines * (width + 3));
		int line = firstLine;
		boolean lineStart = true;
		for (int i = 0; i <= code.length(); i++) {
			if (lineStart) {
				String s = Integer.toString(line);
				for (int p = s.length(); p < width; p++) {
					out.append(' ');
				}
				out.append(s).append("| ");
				lineStart = false;
			}
			if (i == code.length()) {
				break;
			}
			char c = code.charAt(i);
			out.append(c);
			if (c == '\n') {
				line++;
				lineStart = true;
			}
		}
		return out.toString();
	}

	private static final class Slice {
		final String scope;
		final String methodDescriptor;
		final String rawCode;
		final int firstLine;

		Slice(String scope, String methodDescriptor, String rawCode, int firstLine) {
			this.scope = scope;
			this.methodDescriptor = methodDescriptor;
			this.rawCode = rawCode;
			this.firstLine = firstLine;
		}
	}
}
