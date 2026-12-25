package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.project.DumbService;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiType;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlText;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ParameterCompletion extends CompletionContributor {
    private static final Pattern HASH_PREFIX = Pattern.compile(
            "(?<!\\\\)#\\{\\s*((?:" + ParameterModel.NAME + "(?:" + ParameterModel.PLACEHOLDER_INDEX + ")?[.])*)([a-zA-Z_0-9]*)$");
    private static final Pattern HASH_OPTION_KEY = Pattern.compile(
            "(?<!\\\\)#\\{\\s*" + ParameterModel.PLACEHOLDER_PATH + "((?:\\s*,\\s*[a-zA-Z_0-9]+\\s*=\\s*[^,}]+)*)\\s*,\\s*([a-zA-Z_0-9]*)$");
    private static final Pattern HASH_OPTION_VAL = Pattern.compile(
            "(?<!\\\\)#\\{\\s*" + ParameterModel.PLACEHOLDER_PATH + "(?:\\s*,\\s*[a-zA-Z_0-9]+\\s*=\\s*[^,}]+)*\\s*,\\s*([a-zA-Z_0-9]+)\\s*=\\s*([a-zA-Z_0-9]*)$");

    private static final List<String> PLACEHOLDER_OPTION_KEYS = List.of(
            "jdbcType", "javaType", "typeHandler", "mode", "numericScale", "resultMap"
    );

    private static final List<String> JDBC_TYPES = List.of(
            "VARCHAR", "BIGINT", "INTEGER", "DECIMAL", "NUMERIC", "TIMESTAMP", "DATE", "TIME",
            "BOOLEAN", "BIT", "TINYINT", "SMALLINT", "FLOAT", "DOUBLE", "CHAR", "CLOB", "BLOB",
            "BINARY", "VARBINARY", "LONGVARCHAR", "NVARCHAR", "NCHAR", "NCLOB", "OTHER", "CURSOR", "NULL", "ARRAY"
    );

    private static final List<String> PARAM_MODES = List.of("IN", "OUT", "INOUT");

    @Override
    public void fillCompletionVariants(@NotNull CompletionParameters parameters, @NotNull CompletionResultSet result) {
        if (parameters.getCompletionType() != CompletionType.BASIC || parameters.getOffset() == 0
                || DumbService.isDumb(parameters.getOriginalFile().getProject())) return;

        // 1. Attribute completion: OGNL attributes and keyProperty
        XmlAttributeValue attrValue = PsiTreeUtil.getParentOfType(parameters.getPosition(), XmlAttributeValue.class, false);
        if (attrValue != null && attrValue.getParent() instanceof XmlAttribute) {
            XmlAttribute attr = (XmlAttribute) attrValue.getParent();
            if (SqlIncludeSupport.isIncludePropertyValueAttribute(attr)) {
                String typed = XmlIdCompletion.typedPrefix(attrValue, parameters.getOffset());
                if (typed != null) completeIncludePropertyValue(attr, typed, result);
                return;
            }
            if (ParameterModel.isOgnlAttribute(attr)) {
                String typed = XmlIdCompletion.typedPrefix(attrValue, parameters.getOffset());
                if (typed == null) return;
                OgnlParser.CompletionContext ctx = OgnlParser.completionContext(typed, true);
                if (ctx == null) return;
                ParameterModel.Scope scope = ParameterModel.scopeAt(attrValue);
                if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
                emitChoices(scope, ctx.qualifierSteps, ctx.prefix, true, result);
            } else if (KeyPropertySupport.isKeyPropertyAttribute(attr)) {
                KeyPropertySupport.fillCompletion(attr, attrValue, parameters.getOffset(), result);
            }
            return;
        }

        // 2. XmlText completion (plain text and CDATA): #{...} (path & option attributes) and ${...}
        PsiElement leaf = parameters.getOriginalFile().findElementAt(parameters.getOffset() - 1);
        XmlText text = PsiTreeUtil.getParentOfType(leaf, XmlText.class);
        if (text == null) return;
        int relOffset = parameters.getOffset() - text.getTextRange().getStartOffset();
        if (relOffset < 0 || relOffset > text.getTextLength()) return;
        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(text);
        XmlSqlTextSupport.Chunk chunk = chunkList.chunkAtXmlTextOffset(relOffset);
        if (chunk == null) return;
        String before = chunk.rawText.substring(0, relOffset - chunk.rawStartInXmlText);

        Matcher hash = HASH_PREFIX.matcher(before);
        if (hash.find()) {
            ParameterModel.Scope scope = ParameterModel.scopeAt(text);
            if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
            List<OgnlParser.QualifierStep> qualifiers = OgnlParser.parsePlaceholderQualifier(hash.group(1));
            if (qualifiers == null) return;
            emitChoices(scope, qualifiers, hash.group(2), false, result);
            return;
        }

        // #{prop, jdbcType=<caret>} / #{prop, mode=<caret>}
        Matcher optVal = HASH_OPTION_VAL.matcher(before);
        if (optVal.find() && ParameterModel.enclosingStatementOrSql(text) != null) {
            String key = optVal.group(1);
            String prefix = optVal.group(2);
            CompletionResultSet filtered = result.withPrefixMatcher(prefix);
            if ("jdbcType".equals(key)) {
                for (String jt : JDBC_TYPES) {
                    filtered.addElement(LookupElementBuilder.create(jt).withTypeText("JdbcType", true));
                }
            } else if ("mode".equals(key)) {
                for (String mode : PARAM_MODES) {
                    filtered.addElement(LookupElementBuilder.create(mode).withTypeText("ParameterMode", true));
                }
            }
            return;
        }

        // #{prop, <caret>} / #{prop, jdbc<caret>}
        Matcher optKey = HASH_OPTION_KEY.matcher(before);
        if (optKey.find() && ParameterModel.enclosingStatementOrSql(text) != null) {
            String existing = optKey.group(1);
            String prefix = optKey.group(2);
            Set<String> used = new HashSet<>();
            for (String part : existing.split(",")) {
                int eq = part.indexOf('=');
                if (eq > 0) used.add(part.substring(0, eq).trim());
            }
            CompletionResultSet filtered = result.withPrefixMatcher(prefix);
            for (String option : PLACEHOLDER_OPTION_KEYS) {
                if (!used.contains(option)) {
                    filtered.addElement(LookupElementBuilder.create(option + "=")
                            .withPresentableText(option)
                            .withTypeText("MyBatis option", true));
                }
            }
            return;
        }

        // Check if cursor is inside an unclosed ${...} expression in `before`
        String dollarPrefix = openDollarPrefix(before);
        if (dollarPrefix != null) {
            ParameterModel.Scope scope = ParameterModel.scopeAt(text);
            if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
            // Static <include><property> keys apply only directly at the start of ${...} (never after #root. / #this. / operators).
            if (dollarPrefix.matches("[a-zA-Z_0-9._-]*")) {
                emitIncludePropertyChoices(scope, dollarPrefix, result);
            }
            OgnlParser.CompletionContext ctx = OgnlParser.completionContext(dollarPrefix, !chunk.cdata);
            if (ctx == null) return;
            emitChoices(scope, ctx.qualifierSteps, ctx.prefix, true, result);
        }
    }

    private static void completeIncludePropertyValue(XmlAttribute attr, String typed, CompletionResultSet result) {
        int open = typed.lastIndexOf("${");
        if (open < 0 || typed.indexOf('}', open + 2) >= 0) return;
        String prefix = typed.substring(open + 2);
        if (!prefix.matches("[a-zA-Z_0-9.-]*")) return;
        XmlTag propertyTag = attr.getParent();
        XmlTag includeTag = propertyTag == null ? null : propertyTag.getParentTag();
        if (includeTag == null) return;
        ParameterModel.Scope scope = ParameterModel.scopeAtIncludeSite(includeTag);
        if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
        emitIncludePropertyChoices(scope, prefix, result);
    }

    private static void emitIncludePropertyChoices(ParameterModel.Scope scope, String prefix, CompletionResultSet result) {
        if (scope.models.isEmpty()) return;
        Map<String, ParameterModel.IncludeProp> first = scope.models.get(0).includeProperties;
        if (first.isEmpty()) return;
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        for (Map.Entry<String, ParameterModel.IncludeProp> entry : first.entrySet()) {
            String key = entry.getKey();
            String commonVal = entry.getValue().resolvedValue;
            boolean presentInAll = true;
            for (int i = 1; i < scope.models.size(); i++) {
                ParameterModel.IncludeProp other = scope.models.get(i).includeProperties.get(key);
                if (other == null) {
                    presentInAll = false;
                    break;
                }
                if (commonVal != null && !Objects.equals(commonVal, other.resolvedValue)) {
                    commonVal = null;
                }
            }
            if (!presentInAll) continue;
            String typeText = (commonVal != null && !commonVal.isEmpty())
                    ? "include property: " + commonVal
                    : "include property";
            filtered.addElement(LookupElementBuilder.create(key).withTypeText(typeText, true));
        }
    }

    private static String openDollarPrefix(String before) {
        List<ParameterModel.SqlExpr> exprs = ParameterModel.scanSqlExpressions(before);
        if (exprs.isEmpty()) return null;
        ParameterModel.SqlExpr last = exprs.get(exprs.size() - 1);
        if (!last.dollar || last.closed) return null;
        return before.substring(last.contentStart);
    }

    private static void emitChoices(ParameterModel.Scope scope, List<OgnlParser.QualifierStep> qualifierSteps,
                                    String prefix, boolean ognl, CompletionResultSet result) {
        List<Map<String, ParameterModel.Binding>> maps = new ArrayList<>(scope.models.size());
        for (ParameterModel model : scope.models) {
            if (qualifierSteps.isEmpty()) {
                maps.add(model.roots);
            } else {
                PsiType receiverType = model.resolveQualifierType(qualifierSteps, ognl);
                if (receiverType == null) return;
                maps.add(ParameterModel.properties(receiverType));
            }
        }
        if (maps.isEmpty()) return;

        // Trusted completion for multi-caller/shared fragments: only offer bindings present in every call site.
        Map<String, ParameterModel.Binding> first = maps.get(0);
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        for (Map.Entry<String, ParameterModel.Binding> entry : first.entrySet()) {
            String key = entry.getKey();
            PsiType commonType = entry.getValue().type;
            boolean presentInAll = true;
            for (int i = 1; i < maps.size(); i++) {
                ParameterModel.Binding other = maps.get(i).get(key);
                if (other == null) {
                    presentInAll = false;
                    break;
                }
                if (commonType != null && !Objects.equals(commonType, other.type)) {
                    commonType = null;
                }
            }
            if (!presentInAll) continue;
            LookupElementBuilder builder = LookupElementBuilder.create(key);
            if (commonType != null) {
                builder = builder.withTypeText(commonType.getPresentableText(), true);
            }
            filtered.addElement(builder);
        }
    }
}
