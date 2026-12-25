package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PropertyUtilBase;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.util.TypeConversionUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Static MyBatis {@code keyProperty} support for {@code <insert>}, {@code <update>},
 * and {@code <selectKey>} (completion, references, conservative validation, safe rename, and Add @Param).
 */
final class KeyPropertySupport {
    static final class KeySegment {
        final String name;
        final int rawStart; // relative to XmlAttributeValue text
        final int rawEnd;   // relative to XmlAttributeValue text
        final boolean encoded;

        KeySegment(String name, int rawStart, int rawEnd, boolean encoded) {
            this.name = name;
            this.rawStart = rawStart;
            this.rawEnd = rawEnd;
            this.encoded = encoded;
        }

        TextRange rangeInAttrValue() {
            return new TextRange(rawStart, rawEnd);
        }

        TextRange rangeInFile(XmlAttributeValue value) {
            int base = value.getTextRange().getStartOffset();
            return new TextRange(base + rawStart, base + rawEnd);
        }
    }

    static final class KeyEntry {
        final List<KeySegment> segments;

        KeyEntry(List<KeySegment> segments) {
            this.segments = segments;
        }

        KeySegment root() {
            return segments.get(0);
        }
    }

    static final class ParsedKeyProperties {
        final List<KeyEntry> entries;
        final boolean valid;
        final boolean hasEncodedChar;

        ParsedKeyProperties(List<KeyEntry> entries, boolean valid, boolean hasEncodedChar) {
            this.entries = entries;
            this.valid = valid;
            this.hasEncodedChar = hasEncodedChar;
        }
    }

    static final class ResolvedKeySegment {
        final KeySegment segment;
        final PsiType ownerType;
        final boolean checkableOwner;
        final ParameterModel.Binding binding;

        ResolvedKeySegment(KeySegment segment, PsiType ownerType, boolean checkableOwner,
                           ParameterModel.Binding binding) {
            this.segment = segment;
            this.ownerType = ownerType;
            this.checkableOwner = checkableOwner;
            this.binding = binding;
        }
    }

    private KeyPropertySupport() {}

    static boolean isSelectKeyTag(@Nullable XmlTag tag) {
        if (!MapperStatements.isMapperTag(tag) || !"selectKey".equals(tag.getName())) return false;
        XmlTag parent = tag.getParentTag();
        if (!MapperStatements.isMapperTag(parent)) return false;
        String parentName = parent.getName();
        return ("insert".equals(parentName) || "update".equals(parentName))
                && MapperStatements.isMapper(parent.getParentTag());
    }

    static boolean isKeyPropertyAttribute(@Nullable XmlAttribute attribute) {
        if (attribute == null || !"keyProperty".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) {
            return false;
        }
        XmlTag tag = attribute.getParent();
        if (!MapperStatements.isMapperTag(tag)) return false;
        if (isSelectKeyTag(tag)) {
            XmlTag stmt = tag.getParentTag();
            return stmt != null && stmt.getAttribute("lang") == null;
        }
        String name = tag.getName();
        return ("insert".equals(name) || "update".equals(name))
                && tag.getAttribute("lang") == null
                && MapperStatements.isMapper(tag.getParentTag());
    }

    @Nullable
    static XmlTag enclosingStatement(@Nullable XmlAttribute keyPropAttr) {
        if (!isKeyPropertyAttribute(keyPropAttr)) return null;
        XmlTag tag = keyPropAttr.getParent();
        return isSelectKeyTag(tag) ? tag.getParentTag() : tag;
    }

    @Nullable
    static ParameterModel methodModel(@Nullable XmlAttribute keyPropAttr) {
        XmlTag stmt = enclosingStatement(keyPropAttr);
        if (stmt == null) return null;
        XmlAttribute id = stmt.getAttribute("id");
        if (id == null || id.getValueElement() == null) return null;
        Set<PsiMethod> methods = MapperStatements.methods(id.getValueElement());
        if (methods.size() != 1) return null;
        return ParameterModel.forMethod(methods.iterator().next());
    }

    @NotNull
    static ParsedKeyProperties parse(@NotNull XmlAttributeValue value) {
        TextRange innerRange = ElementManipulators.getValueTextRange(value);
        if (innerRange.isEmpty()) {
            return new ParsedKeyProperties(Collections.emptyList(), false, false);
        }
        String rawInner = innerRange.substring(value.getText());
        if (rawInner.contains("${") || rawInner.contains("#{")) {
            return new ParsedKeyProperties(Collections.emptyList(), false, false);
        }
        OgnlParser.DecodedText decoded = OgnlParser.decodeXml(rawInner);
        String text = decoded.text;
        int valueStart = innerRange.getStartOffset();

        List<KeyEntry> entries = new ArrayList<>();
        boolean valid = true;
        boolean anyEncoded = false;
        int n = text.length();
        int idx = 0;
        while (idx <= n) {
            int comma = text.indexOf(',', idx);
            int partEnd = comma < 0 ? n : comma;
            int s = idx;
            while (s < partEnd && Character.isWhitespace(text.charAt(s))) s++;
            int e = partEnd;
            while (e > s && Character.isWhitespace(text.charAt(e - 1))) e--;
            if (s == e) {
                valid = false;
            } else {
                String item = text.substring(s, e);
                if (!item.matches(ParameterModel.PATH)) {
                    valid = false;
                } else {
                    List<KeySegment> segs = new ArrayList<>();
                    int segOff = s;
                    for (String part : item.split("[.]")) {
                        int segEnd = segOff + part.length();
                        boolean encoded = decoded.hasEncodedChar(segOff, segEnd);
                        if (encoded) anyEncoded = true;
                        segs.add(new KeySegment(part,
                                valueStart + decoded.rawStart(segOff),
                                valueStart + decoded.rawEnd(segEnd),
                                encoded));
                        segOff = segEnd + 1;
                    }
                    entries.add(new KeyEntry(segs));
                }
            }
            if (comma < 0) break;
            idx = comma + 1;
        }
        if (entries.isEmpty()) valid = false;
        return new ParsedKeyProperties(entries, valid, anyEncoded);
    }

    private static boolean isJdbc3KeyGeneratorAttr(XmlAttribute attr) {
        XmlTag tag = attr.getParent();
        return tag != null && ("insert".equals(tag.getName()) || "update".equals(tag.getName()));
    }

    private static boolean isUnannotatedSingleParam(ParameterModel model) {
        return model.parameters.size() == 1 && !model.fullyNamed;
    }

    @Nullable
    private static PsiType unwrapBatchType(@Nullable PsiType type) {
        if (type == null) return null;
        if (type instanceof PsiArrayType) return ((PsiArrayType) type).getComponentType();
        if (InheritanceUtil.isInheritor(type, "java.lang.Iterable")) {
            return PsiUtil.substituteTypeParameter(type, "java.lang.Iterable", 0, false);
        }
        return type;
    }

    private static boolean isCollectionOrArray(@Nullable PsiType type) {
        return type instanceof PsiArrayType || InheritanceUtil.isInheritor(type, "java.lang.Iterable");
    }

    /**
     * Resolves a single comma-separated {@code keyProperty} path against the method's parameter model.
     */
    @NotNull
    static List<ResolvedKeySegment> resolveEntry(@NotNull XmlAttribute attr, @NotNull ParameterModel model,
                                                 @NotNull KeyEntry entry) {
        boolean jdbc3 = isJdbc3KeyGeneratorAttr(attr);
        List<KeySegment> segs = entry.segments;
        if (segs.isEmpty()) return Collections.emptyList();

        // Case 1 & 2: Single unannotated parameter (bean, or Collection/Array on <insert>/<update>).
        if (isUnannotatedSingleParam(model)) {
            PsiType singleType = model.parameters.get(0).getType();
            PsiType rootType = (jdbc3 && isCollectionOrArray(singleType)) ? unwrapBatchType(singleType) : singleType;
            return resolveOnType(rootType, segs, 0);
        }

        // Case 3: Single @Param parameter on <insert>/<update> with bare 1-segment keyProperty="id"
        // (Jdbc3KeyGenerator unwraps the single parameter — and collection/array element — when no prefix matches).
        if (jdbc3 && model.parameters.size() == 1 && segs.size() == 1) {
            // Without a dot this names the writable bean property, even if an alias has the same name.
            PsiType singleType = model.parameters.get(0).getType();
            PsiType unwrapped = isCollectionOrArray(singleType) ? unwrapBatchType(singleType) : singleType;
            return resolveOnType(unwrapped, segs, 0);
        }

        // Case 4: Named / multi-param (or <selectKey>, or prefixed root.prop...).
        List<ResolvedKeySegment> out = new ArrayList<>(segs.size());
        KeySegment first = segs.get(0);
        ParameterModel.Binding rootBinding = model.roots.get(first.name);
        out.add(new ResolvedKeySegment(first, null, false, rootBinding));
        if (rootBinding == null || rootBinding.type == null || segs.size() == 1) {
            return out;
        }
        PsiType nextOwner = (jdbc3 && isCollectionOrArray(rootBinding.type))
                ? unwrapBatchType(rootBinding.type)
                : rootBinding.type;
        out.addAll(resolveOnType(nextOwner, segs, 1));
        return out;
    }

    @NotNull
    private static List<ResolvedKeySegment> resolveOnType(@Nullable PsiType startOwner, List<KeySegment> segs, int fromIdx) {
        List<ResolvedKeySegment> out = new ArrayList<>();
        PsiType owner = startOwner;
        for (int i = fromIdx; i < segs.size(); i++) {
            if (owner == null) break;
            KeySegment seg = segs.get(i);
            boolean checkable = ResultMapModel.isCheckableBean(owner);
            boolean isLeaf = (i == segs.size() - 1);
            ParameterModel.Binding next = isLeaf
                    ? keyTargetProperties(owner).get(seg.name)
                    : ParameterModel.resolvePropertyStep(owner, seg.name, false);
            out.add(new ResolvedKeySegment(seg, owner, checkable, next));
            if (next == null) break;
            owner = next.type;
        }
        return out;
    }

    /**
     * Properties usable as the final writable target of {@code keyProperty}:
     * non-static fields, JavaBean setters, and getters (to stay conservative on synthetic/Lombok classes).
     */
    @NotNull
    static Map<String, ParameterModel.Binding> keyTargetProperties(@Nullable PsiType type) {
        if (!(type instanceof PsiClassType)) return Collections.emptyMap();
        PsiClassType.ClassResolveResult resolved = ((PsiClassType) type).resolveGenerics();
        PsiClass c = resolved.getElement();
        if (c == null || c instanceof PsiTypeParameter
                || InheritanceUtil.isInheritor(type, "java.util.Map")
                || InheritanceUtil.isInheritor(type, "java.lang.Iterable")
                || c.getQualifiedName() == null || c.getQualifiedName().startsWith("java.")) {
            return Collections.emptyMap();
        }
        PsiSubstitutor baseSub = resolved.getSubstitutor();
        Map<String, ParameterModel.Binding> result = new LinkedHashMap<>();
        for (PsiField f : c.getAllFields()) {
            if (!f.hasModifierProperty(PsiModifier.STATIC)) {
                PsiSubstitutor sub = superSubstitutor(f.getContainingClass(), c, baseSub);
                result.putIfAbsent(f.getName(), new ParameterModel.Binding(f, sub.substitute(f.getType())));
            }
        }
        for (PsiMethod m : c.getAllMethods()) {
            if (m.hasModifierProperty(PsiModifier.STATIC)) continue;
            if (PropertyUtilBase.isSimplePropertySetter(m)) {
                String name = PropertyUtilBase.getPropertyNameBySetter(m);
                if (name != null) {
                    PsiSubstitutor sub = superSubstitutor(m.getContainingClass(), c, baseSub);
                    PsiParameter[] params = m.getParameterList().getParameters();
                    PsiType propType = params.length == 1 ? sub.substitute(params[0].getType()) : null;
                    result.putIfAbsent(name, new ParameterModel.Binding(m, propType));
                }
            } else if (PropertyUtilBase.isSimplePropertyGetter(m)) {
                String name = PropertyUtilBase.getPropertyNameByGetter(m);
                if (name != null && !"class".equals(name)) {
                    PsiSubstitutor sub = superSubstitutor(m.getContainingClass(), c, baseSub);
                    result.putIfAbsent(name, new ParameterModel.Binding(m, sub.substitute(m.getReturnType())));
                }
            }
        }
        return result;
    }

    private static PsiSubstitutor superSubstitutor(PsiClass declaring, PsiClass derived, PsiSubstitutor derivedSub) {
        if (declaring == null || declaring.equals(derived)) return derivedSub;
        return TypeConversionUtil.getSuperClassSubstitutor(declaring, derived, derivedSub);
    }

    static void fillCompletion(@NotNull XmlAttribute attr, @NotNull XmlAttributeValue attrValue,
                               int offset, @NotNull CompletionResultSet result) {
        ParameterModel model = methodModel(attr);
        if (model == null) return;
        String typed = XmlIdCompletion.typedPrefix(attrValue, offset);
        if (typed == null || typed.contains("${") || typed.contains("#{")) return;
        int lastComma = typed.lastIndexOf(',');
        String current = (lastComma >= 0 ? typed.substring(lastComma + 1) : typed).stripLeading();
        if (current.contains(" ") || current.contains("\t") || current.contains("\n")) return;

        int lastDot = current.lastIndexOf('.');
        String prefix = lastDot >= 0 ? current.substring(lastDot + 1) : current;
        if (!prefix.matches("[a-zA-Z_0-9]*")) return;

        boolean jdbc3 = isJdbc3KeyGeneratorAttr(attr);
        Map<String, ParameterModel.Binding> choices = new LinkedHashMap<>();
        if (lastDot < 0) {
            if (isUnannotatedSingleParam(model)) {
                PsiType singleType = model.parameters.get(0).getType();
                PsiType targetType = (jdbc3 && isCollectionOrArray(singleType)) ? unwrapBatchType(singleType) : singleType;
                choices.putAll(keyTargetProperties(targetType));
            } else {
                choices.putAll(model.roots);
                if (jdbc3 && model.parameters.size() == 1) {
                    PsiType singleType = model.parameters.get(0).getType();
                    PsiType targetType = isCollectionOrArray(singleType) ? unwrapBatchType(singleType) : singleType;
                    for (Map.Entry<String, ParameterModel.Binding> e : keyTargetProperties(targetType).entrySet()) {
                        choices.putIfAbsent(e.getKey(), e.getValue());
                    }
                }
            }
        } else {
            String qualifier = current.substring(0, lastDot);
            if (!qualifier.matches(ParameterModel.PATH)) return;
            String[] parts = qualifier.split("[.]");
            PsiType owner;
            int startIdx;
            if (isUnannotatedSingleParam(model)) {
                PsiType singleType = model.parameters.get(0).getType();
                owner = (jdbc3 && isCollectionOrArray(singleType)) ? unwrapBatchType(singleType) : singleType;
                startIdx = 0;
            } else {
                ParameterModel.Binding root = model.roots.get(parts[0]);
                if (root == null || root.type == null) return;
                owner = (jdbc3 && isCollectionOrArray(root.type)) ? unwrapBatchType(root.type) : root.type;
                startIdx = 1;
            }
            for (int i = startIdx; i < parts.length; i++) {
                ParameterModel.Binding next = ParameterModel.resolvePropertyStep(owner, parts[i], false);
                if (next == null || next.type == null) return;
                owner = next.type;
            }
            choices.putAll(keyTargetProperties(owner));
        }

        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        for (Map.Entry<String, ParameterModel.Binding> entry : choices.entrySet()) {
            LookupElementBuilder builder = LookupElementBuilder.create(entry.getKey());
            if (entry.getValue().type != null) {
                builder = builder.withTypeText(entry.getValue().type.getPresentableText(), true);
            }
            filtered.addElement(builder);
        }
    }

    static void addReferences(@NotNull List<PsiReference> refs, @NotNull XmlAttribute attr,
                              @NotNull XmlAttributeValue value) {
        ParameterModel model = methodModel(attr);
        if (model == null) return;
        ParsedKeyProperties parsed = parse(value);
        for (KeyEntry entry : parsed.entries) {
            List<ResolvedKeySegment> resolved = resolveEntry(attr, model, entry);
            for (ResolvedKeySegment seg : resolved) {
                if (seg.binding == null) break;
                if (seg.binding.target == null) continue;
                refs.add(new ParameterReferences.BindingReference(value, seg.segment.rangeInAttrValue(), seg.binding.target));
            }
        }
    }

    static void annotate(@NotNull XmlAttribute attr, @NotNull XmlAttributeValue value,
                         @NotNull AnnotationHolder holder) {
        ParameterModel model = methodModel(attr);
        if (model == null) return;
        ParsedKeyProperties parsed = parse(value);
        if (!parsed.valid) return;

        for (KeyEntry entry : parsed.entries) {
            List<ResolvedKeySegment> resolved = resolveEntry(attr, model, entry);
            if (resolved.isEmpty()) continue;
            for (int i = 0; i < resolved.size(); i++) {
                ResolvedKeySegment seg = resolved.get(i);
                if (seg.binding != null) continue;
                if (i == 0 && seg.ownerType == null) {
                    if (model.fullyNamed && !ParameterModel.reserved(seg.segment.name)) {
                        holder.newAnnotation(HighlightSeverity.WEAK_WARNING,
                                        "No explicit MyBatis parameter named '" + seg.segment.name + "'")
                                .range(seg.segment.rangeInFile(value)).create();
                    }
                } else if (seg.checkableOwner && seg.ownerType != null) {
                    PsiClass ownerClass = PsiUtil.resolveClassInType(seg.ownerType);
                    String ownerName = ownerClass != null && ownerClass.getQualifiedName() != null
                            ? ownerClass.getQualifiedName() : seg.ownerType.getPresentableText();
                    holder.newAnnotation(HighlightSeverity.WEAK_WARNING,
                                    "Unknown MyBatis property '" + seg.segment.name + "' in " + ownerName)
                            .range(seg.segment.rangeInFile(value)).create();
                }
                break;
            }
        }
    }

    /**
     * Preflight check for {@link AddParamIntention} (only called when {@code baseModel.parameters.size() >= 2}).
     * Accepts {@code keyProperty} only when every entry is statically valid and starts with an already-proven
     * root in {@code baseModel.roots} (e.g. existing {@code @Param} or {@code paramN}).
     */
    static boolean safeForAddParam(@NotNull XmlAttribute attr, @NotNull ParameterModel baseModel,
                                   @NotNull Set<String> addedNames) {
        if (!isKeyPropertyAttribute(attr)) return false;
        XmlAttributeValue value = attr.getValueElement();
        if (value == null) return false;
        ParsedKeyProperties parsed = parse(value);
        if (!parsed.valid || parsed.hasEncodedChar) return false;
        for (KeyEntry entry : parsed.entries) {
            String root = entry.root().name;
            if (addedNames.contains(root) || !baseModel.roots.containsKey(root)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Preflight check for statically safe {@code @Param} alias rename when {@code keyProperty} is present.
     */
    static boolean safeForParamRename(@NotNull XmlAttribute attr, @NotNull ParameterModel model,
                                      @NotNull String destination) {
        if (!isKeyPropertyAttribute(attr)) return false;
        XmlAttributeValue value = attr.getValueElement();
        if (value == null || !value.isWritable()) return false;
        ParsedKeyProperties parsed = parse(value);
        if (!parsed.valid || parsed.hasEncodedChar) return false;

        boolean jdbc3 = isJdbc3KeyGeneratorAttr(attr);
        for (KeyEntry entry : parsed.entries) {
            List<ResolvedKeySegment> resolved = resolveEntry(attr, model, entry);
            if (resolved.isEmpty()) return false;
            ResolvedKeySegment first = resolved.get(0);
            if (first.binding == null) return false;

            // Single-@Param bare keyProperty="id" unwrapped onto bean/element property:
            // safe iff resolved on a checkable bean and destination doesn't collide with that property name.
            if (jdbc3 && model.parameters.size() == 1 && entry.segments.size() == 1 && first.ownerType != null) {
                if (!first.checkableOwner || destination.equals(first.segment.name)) return false;
                continue;
            }

            // Otherwise root must be a bound parameter root; if it's a @Param literal, require exact registered ref.
            if (first.binding.target instanceof PsiLiteralExpression) {
                int absOffset = value.getTextRange().getStartOffset() + first.segment.rawStart;
                PsiReference ref = value.getContainingFile().findReferenceAt(absOffset);
                if (!(ref instanceof ParameterReferences.BindingReference)
                        || ref.resolve() != first.binding.target
                        || ref.getRangeInElement().getLength() != first.segment.name.length()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Preflight check for local alias rename when enclosing statement has {@code keyProperty}:
     * {@code keyProperty} never sees foreach/bind locals, so require static validity and no destination collision.
     */
    static boolean safeForLocalRename(@NotNull XmlAttribute attr, @NotNull String destination) {
        if (!isKeyPropertyAttribute(attr)) return false;
        XmlAttributeValue value = attr.getValueElement();
        if (value == null) return false;
        ParsedKeyProperties parsed = parse(value);
        if (!parsed.valid || parsed.hasEncodedChar) return false;
        for (KeyEntry entry : parsed.entries) {
            if (destination.equals(entry.root().name)) return false;
        }
        return true;
    }
}
