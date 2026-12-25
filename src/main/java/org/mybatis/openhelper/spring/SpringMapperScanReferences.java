package org.mybatis.openhelper.spring;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Provides PSI navigation references for:
 * <ul>
 *   <li>{@code @MapperScan("com.demo.mapper")} / {@code basePackages} package string literals in Java</li>
 *   <li>Spring XML {@code MapperScannerConfigurer.basePackage} and {@code MapperFactoryBean.mapperInterface}</li>
 * </ul>
 */
public final class SpringMapperScanReferences extends PsiReferenceContributor {

    static final class JavaPackageLiteralReference extends PsiReferenceBase<PsiLiteralExpression> {
        private final String packageName;

        JavaPackageLiteralReference(@NotNull PsiLiteralExpression element,
                                    @NotNull TextRange range,
                                    @NotNull String packageName) {
            super(element, range, true);
            this.packageName = packageName;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return JavaPsiFacade.getInstance(myElement.getProject()).findPackage(packageName);
        }
    }

    static final class JavaClassLiteralReference extends PsiReferenceBase<PsiLiteralExpression> {
        private final String fqn;

        JavaClassLiteralReference(@NotNull PsiLiteralExpression element,
                                  @NotNull TextRange range,
                                  @NotNull String fqn) {
            super(element, range, true);
            this.fqn = fqn;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return MapperXmlSupport.resolveUniqueClass(myElement, fqn, false);
        }
    }

    static final class XmlPackageReference extends PsiReferenceBase<XmlAttributeValue> {
        private final String packageName;

        XmlPackageReference(@NotNull XmlAttributeValue element,
                            @NotNull TextRange range,
                            @NotNull String packageName) {
            super(element, range, true);
            this.packageName = packageName;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return JavaPsiFacade.getInstance(myElement.getProject()).findPackage(packageName);
        }
    }

    static final class XmlMapperClassReference extends PsiReferenceBase<XmlAttributeValue> {
        private final String fqn;

        XmlMapperClassReference(@NotNull XmlAttributeValue element,
                                @NotNull TextRange range,
                                @NotNull String fqn) {
            super(element, range, true);
            this.fqn = fqn;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return MapperXmlSupport.resolveUniqueClass(myElement, fqn, false);
        }
    }

    static final class XmlValueTagPackageReference extends PsiReferenceBase<XmlTag> {
        private final String packageName;

        XmlValueTagPackageReference(@NotNull XmlTag element,
                                    @NotNull TextRange range,
                                    @NotNull String packageName) {
            super(element, range, true);
            this.packageName = packageName;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return JavaPsiFacade.getInstance(myElement.getProject()).findPackage(packageName);
        }
    }

    static final class XmlValueTagClassReference extends PsiReferenceBase<XmlTag> {
        private final String fqn;

        XmlValueTagClassReference(@NotNull XmlTag element,
                                  @NotNull TextRange range,
                                  @NotNull String fqn) {
            super(element, range, true);
            this.fqn = fqn;
        }

        @Override
        public @Nullable PsiElement resolve() {
            return MapperXmlSupport.resolveUniqueClass(myElement, fqn, false);
        }
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(PsiLiteralExpression.class),
                new PsiReferenceProvider() {
                    @Override
                    public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element,
                                                                           @NotNull ProcessingContext context) {
                        if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                        if (!(element instanceof PsiLiteralExpression)) return PsiReference.EMPTY_ARRAY;
                        PsiLiteralExpression literal = (PsiLiteralExpression) element;
                        Object value = literal.getValue();
                        if (!(value instanceof String)) return PsiReference.EMPTY_ARRAY;
                        String raw = (String) value;
                        if (raw.isBlank() || raw.contains("${") || raw.contains("#{")) {
                            return PsiReference.EMPTY_ARRAY;
                        }
                        if (isMapperScanPackageLiteral(literal)) {
                            if (raw.contains("*")) return PsiReference.EMPTY_ARRAY;
                            TextRange range = ElementManipulators.getValueTextRange(literal);
                            if (range.isEmpty()) return PsiReference.EMPTY_ARRAY;
                            TextRange trimmed = MapperXmlSupport.trimmedRange(range, range.substring(literal.getText()));
                            if (trimmed == null) return PsiReference.EMPTY_ARRAY;
                            return new PsiReference[]{new JavaPackageLiteralReference(literal, trimmed, raw.trim())};
                        }
                        if (isProgrammaticTypeAliasesPackageLiteral(literal)
                                || isProgrammaticMapperScannerBasePackageLiteral(literal)) {
                            return buildJavaPackageListReferences(literal);
                        }
                        if (isProgrammaticRegistryPackageLiteral(literal)) {
                            if (raw.contains("*") || raw.contains(",") || raw.contains(";")) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            TextRange range = ElementManipulators.getValueTextRange(literal);
                            if (range.isEmpty()) return PsiReference.EMPTY_ARRAY;
                            TextRange trimmed = MapperXmlSupport.trimmedRange(range, range.substring(literal.getText()));
                            if (trimmed == null) return PsiReference.EMPTY_ARRAY;
                            return new PsiReference[]{new JavaPackageLiteralReference(literal, trimmed, raw.trim())};
                        }
                        if (isProgrammaticRegistryClassFqnLiteral(literal)) {
                            TextRange range = ElementManipulators.getValueTextRange(literal);
                            if (range.isEmpty()) return PsiReference.EMPTY_ARRAY;
                            TextRange trimmed = MapperXmlSupport.trimmedRange(range, range.substring(literal.getText()));
                            if (trimmed == null) return PsiReference.EMPTY_ARRAY;
                            return new PsiReference[]{new JavaClassLiteralReference(literal, trimmed, raw.trim())};
                        }
                        return PsiReference.EMPTY_ARRAY;
                    }
                });

        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class),
                new PsiReferenceProvider() {
                    @Override
                    public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element,
                                                                           @NotNull ProcessingContext context) {
                        if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                        if (!(element instanceof XmlAttributeValue)) return PsiReference.EMPTY_ARRAY;
                        XmlAttributeValue attrValue = (XmlAttributeValue) element;
                        if (attrValue.getContainingFile().getFileType() != XmlFileType.INSTANCE
                                || !attrValue.getManager().isInProject(attrValue)) {
                            return PsiReference.EMPTY_ARRAY;
                        }
                        if (!(attrValue.getParent() instanceof XmlAttribute)) return PsiReference.EMPTY_ARRAY;
                        XmlAttribute attr = (XmlAttribute) attrValue.getParent();
                        XmlTag tag = attr.getParent();
                        if (tag == null) return PsiReference.EMPTY_ARRAY;

                        TextRange valueRange = ElementManipulators.getValueTextRange(attrValue);
                        if (valueRange.isEmpty()) return PsiReference.EMPTY_ARRAY;
                        String inner = valueRange.substring(attrValue.getText());
                        if (SpringStaticEval.containsPlaceholder(inner)) return PsiReference.EMPTY_ARRAY;

                        String tagLocal = tag.getLocalName();
                        String attrLocal = attr.getLocalName();

                        // 1. <mybatis:scan base-package="..." annotation="..." marker-interface="..."/>
                        if ("scan".equals(tagLocal) && SpringMyBatisConfigIndex.MYBATIS_SPRING_NS.equals(tag.getNamespace())) {
                            if ("base-package".equals(attrLocal)) {
                                return buildXmlPackageListReferences(attrValue, valueRange, inner);
                            }
                            if ("annotation".equals(attrLocal) || "marker-interface".equals(attrLocal)) {
                                return buildXmlSingleClassReference(attrValue, valueRange, inner);
                            }
                            return PsiReference.EMPTY_ARRAY;
                        }

                        // 2. <bean ... p:...="..." c:...="..."/>
                        if ("bean".equals(tagLocal)) {
                            String beanClass = resolveXmlBeanClass(tag);
                            if (beanClass == null) return PsiReference.EMPTY_ARRAY;
                            if (SpringMyBatisConfigIndex.isSpringPAttr(attr)) {
                                return referencesForSpringBeanProperty(beanClass, attrLocal, attrValue, valueRange, inner);
                            }
                            if (SpringMyBatisConfigIndex.isSpringCAttr(attr)
                                    && beanClass.endsWith("MapperFactoryBean")
                                    && ("mapperInterface".equals(attrLocal) || "_0".equals(attrLocal) || "_".equals(attrLocal))) {
                                return buildXmlSingleClassReference(attrValue, valueRange, inner);
                            }
                            return PsiReference.EMPTY_ARRAY;
                        }

                        if (!"value".equals(attr.getName())) return PsiReference.EMPTY_ARRAY;
                        XmlTag beanTag = tag.getParentTag();
                        if (beanTag == null || !"bean".equals(beanTag.getLocalName())) return PsiReference.EMPTY_ARRAY;
                        String beanClass = resolveXmlBeanClass(beanTag);
                        if (beanClass == null) return PsiReference.EMPTY_ARRAY;

                        // 3. <bean class="...MapperFactoryBean"><constructor-arg value="..."/></bean>
                        if ("constructor-arg".equals(tagLocal) && beanClass.endsWith("MapperFactoryBean")) {
                            if (isMapperFactoryBeanCtorArg(tag)) {
                                return buildXmlSingleClassReference(attrValue, valueRange, inner);
                            }
                            return PsiReference.EMPTY_ARRAY;
                        }

                        // 4. <bean ...><property name="..." value="..."/></bean>
                        if ("property".equals(tagLocal)) {
                            String propName = tag.getAttributeValue("name");
                            if (propName != null) {
                                return referencesForSpringBeanProperty(beanClass, propName, attrValue, valueRange, inner);
                            }
                        }
                        return PsiReference.EMPTY_ARRAY;
                    }
                });

        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlTag.class),
                new PsiReferenceProvider() {
                    @Override
                    public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element,
                                                                           @NotNull ProcessingContext context) {
                        if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                        if (!(element instanceof XmlTag)) return PsiReference.EMPTY_ARRAY;
                        XmlTag valueTag = (XmlTag) element;
                        if (valueTag.getContainingFile().getFileType() != XmlFileType.INSTANCE
                                || !valueTag.getManager().isInProject(valueTag)) {
                            return PsiReference.EMPTY_ARRAY;
                        }
                        if (!"value".equals(valueTag.getLocalName())) return PsiReference.EMPTY_ARRAY;
                        if (!SpringMyBatisConfigIndex.isSupportedXmlValueTag(valueTag)) {
                            return PsiReference.EMPTY_ARRAY;
                        }
                        String tagText = valueTag.getText();
                        int gt = tagText.indexOf('>');
                        int close = tagText.lastIndexOf("</");
                        if (gt < 0 || close <= gt + 1) return PsiReference.EMPTY_ARRAY;
                        String raw = tagText.substring(gt + 1, close);
                        if (raw.isBlank() || raw.indexOf('<') >= 0 || SpringStaticEval.containsPlaceholder(raw)) {
                            return PsiReference.EMPTY_ARRAY;
                        }
                        int contentOffset = gt + 1;
                        XmlTag parent = valueTag.getParentTag();
                        if (parent == null) return PsiReference.EMPTY_ARRAY;
                        String parentLocal = parent.getLocalName();
                        if ("property".equals(parentLocal)) {
                            XmlTag beanTag = parent.getParentTag();
                            if (beanTag == null || !"bean".equals(beanTag.getLocalName())) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            String propName = parent.getAttributeValue("name");
                            if (propName == null) return PsiReference.EMPTY_ARRAY;
                            String beanClass = resolveXmlBeanClass(beanTag);
                            if (beanClass == null) return PsiReference.EMPTY_ARRAY;
                            return referencesForSpringBeanPropertyValueTag(
                                    beanClass, propName, valueTag, contentOffset, raw);
                        }
                        if ("constructor-arg".equals(parentLocal)) {
                            XmlTag beanTag = parent.getParentTag();
                            if (beanTag == null || !"bean".equals(beanTag.getLocalName())) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            String beanClass = resolveXmlBeanClass(beanTag);
                            if (beanClass == null || !beanClass.endsWith("MapperFactoryBean")
                                    || !isMapperFactoryBeanCtorArg(parent)) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            return buildXmlValueTagSingleClassReference(valueTag, contentOffset, raw);
                        }
                        if ("array".equals(parentLocal) || "list".equals(parentLocal) || "set".equals(parentLocal)) {
                            XmlTag propTag = parent.getParentTag();
                            if (propTag == null || !"property".equals(propTag.getLocalName())) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            XmlTag beanTag = propTag.getParentTag();
                            if (beanTag == null || !"bean".equals(beanTag.getLocalName())) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            String propName = propTag.getAttributeValue("name");
                            if (!"typeAliases".equals(propName)) return PsiReference.EMPTY_ARRAY;
                            String beanClass = resolveXmlBeanClass(beanTag);
                            if (beanClass == null || !(beanClass.endsWith("SqlSessionFactoryBean")
                                    || beanClass.endsWith("MybatisSqlSessionFactoryBean"))) {
                                return PsiReference.EMPTY_ARRAY;
                            }
                            return buildXmlValueTagSingleClassReference(valueTag, contentOffset, raw);
                        }
                        return PsiReference.EMPTY_ARRAY;
                    }
                });
    }

    private static boolean isMapperFactoryBeanCtorArg(@NotNull XmlTag arg) {
        String name = arg.getAttributeValue("name");
        String index = arg.getAttributeValue("index");
        String type = arg.getAttributeValue("type");
        boolean nameOk = name == null || name.isBlank() || "mapperInterface".equals(name.trim());
        boolean indexOk = index == null || index.isBlank() || "0".equals(index.trim());
        boolean typeOk = type == null || type.isBlank()
                || "java.lang.Class".equals(type.trim()) || "Class".equals(type.trim());
        return nameOk && indexOk && typeOk;
    }

    @Nullable
    private static String resolveXmlBeanClass(@NotNull XmlTag beanTag) {
        Set<XmlTag> visited = new HashSet<>();
        XmlTag current = beanTag;
        while (current != null && visited.add(current) && visited.size() <= 8) {
            String direct = current.getAttributeValue("class");
            if (direct != null && !direct.isBlank()) return direct.trim();
            String parentId = current.getAttributeValue("parent");
            if (parentId == null || parentId.isBlank()) return null;
            current = findUniqueXmlBeanById(current, parentId.trim());
        }
        return null;
    }

    @Nullable
    private static XmlTag findUniqueXmlBeanById(@NotNull XmlTag context, @NotNull String targetId) {
        PsiFile file = context.getContainingFile();
        if (!(file instanceof com.intellij.psi.xml.XmlFile)) return null;
        com.intellij.psi.xml.XmlDocument doc = ((com.intellij.psi.xml.XmlFile) file).getDocument();
        XmlTag root = doc != null ? doc.getRootTag() : null;
        if (root == null) return null;
        XmlTag match = null;
        for (XmlTag candidate : PsiTreeUtil.findChildrenOfType(root, XmlTag.class)) {
            if (!"bean".equals(candidate.getLocalName())) continue;
            if (targetId.equals(candidate.getAttributeValue("id"))) {
                if (match != null) return null; // ambiguous duplicate id
                match = candidate;
            }
        }
        if (match == null || match == context) return null;
        return match;
    }

    private static PsiReference @NotNull [] referencesForSpringBeanProperty(@NotNull String beanClass,
                                                                            @NotNull String propName,
                                                                            @NotNull XmlAttributeValue attrValue,
                                                                            @NotNull TextRange valueRange,
                                                                            @NotNull String inner) {
        if ("mapperInterface".equals(propName) && beanClass.endsWith("MapperFactoryBean")) {
            return buildXmlSingleClassReference(attrValue, valueRange, inner);
        }
        if (beanClass.endsWith("MapperScannerConfigurer")) {
            if ("basePackage".equals(propName)) {
                return buildXmlPackageListReferences(attrValue, valueRange, inner);
            }
            if ("annotationClass".equals(propName) || "markerInterface".equals(propName)) {
                return buildXmlSingleClassReference(attrValue, valueRange, inner);
            }
        }
        if (beanClass.endsWith("SqlSessionFactoryBean") || beanClass.endsWith("MybatisSqlSessionFactoryBean")) {
            if ("typeAliasesPackage".equals(propName)) {
                return buildXmlPackageListReferences(attrValue, valueRange, inner);
            }
            if ("typeAliasesSuperType".equals(propName)) {
                return buildXmlSingleClassReference(attrValue, valueRange, inner);
            }
            if ("typeAliases".equals(propName)) {
                return buildXmlClassListReferences(attrValue, valueRange, inner);
            }
        }
        return PsiReference.EMPTY_ARRAY;
    }

    private static PsiReference @NotNull [] referencesForSpringBeanPropertyValueTag(@NotNull String beanClass,
                                                                                     @NotNull String propName,
                                                                                     @NotNull XmlTag valueTag,
                                                                                     int contentOffset,
                                                                                     @NotNull String inner) {
        if ("mapperInterface".equals(propName) && beanClass.endsWith("MapperFactoryBean")) {
            return buildXmlValueTagSingleClassReference(valueTag, contentOffset, inner);
        }
        if (beanClass.endsWith("MapperScannerConfigurer")) {
            if ("basePackage".equals(propName)) {
                return buildXmlValueTagPackageListReferences(valueTag, contentOffset, inner);
            }
            if ("annotationClass".equals(propName) || "markerInterface".equals(propName)) {
                return buildXmlValueTagSingleClassReference(valueTag, contentOffset, inner);
            }
        }
        if (beanClass.endsWith("SqlSessionFactoryBean") || beanClass.endsWith("MybatisSqlSessionFactoryBean")) {
            if ("typeAliasesPackage".equals(propName)) {
                return buildXmlValueTagPackageListReferences(valueTag, contentOffset, inner);
            }
            if ("typeAliasesSuperType".equals(propName)) {
                return buildXmlValueTagSingleClassReference(valueTag, contentOffset, inner);
            }
            if ("typeAliases".equals(propName)) {
                return buildXmlValueTagClassListReferences(valueTag, contentOffset, inner);
            }
        }
        return PsiReference.EMPTY_ARRAY;
    }

    private static PsiReference @NotNull [] buildXmlValueTagSingleClassReference(@NotNull XmlTag valueTag,
                                                                                 int contentOffset,
                                                                                 @NotNull String inner) {
        TextRange valueRange = new TextRange(contentOffset, contentOffset + inner.length());
        TextRange trimmed = MapperXmlSupport.trimmedRange(valueRange, inner);
        if (trimmed == null) return PsiReference.EMPTY_ARRAY;
        String fqn = inner.substring(trimmed.getStartOffset() - contentOffset,
                trimmed.getEndOffset() - contentOffset);
        if (SpringStaticEval.containsPlaceholder(fqn)) return PsiReference.EMPTY_ARRAY;
        return new PsiReference[]{new XmlValueTagClassReference(valueTag, trimmed, fqn)};
    }

    private static PsiReference @NotNull [] buildXmlValueTagClassListReferences(@NotNull XmlTag valueTag,
                                                                                int contentOffset,
                                                                                @NotNull String inner) {
        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            if (i == inner.length() || inner.charAt(i) == ',' || inner.charAt(i) == ';') {
                int s = start;
                int e = i;
                while (s < e && Character.isWhitespace(inner.charAt(s))) s++;
                while (e > s && Character.isWhitespace(inner.charAt(e - 1))) e--;
                if (e > s) {
                    String fqn = inner.substring(s, e);
                    if (!SpringStaticEval.containsPlaceholder(fqn)) {
                        refs.add(new XmlValueTagClassReference(valueTag,
                                TextRange.from(contentOffset + s, e - s), fqn));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }

    private static PsiReference @NotNull [] buildXmlValueTagPackageListReferences(@NotNull XmlTag valueTag,
                                                                                  int contentOffset,
                                                                                  @NotNull String inner) {
        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            boolean delim = i == inner.length()
                    || inner.charAt(i) == ','
                    || inner.charAt(i) == ';'
                    || Character.isWhitespace(inner.charAt(i));
            if (delim) {
                if (i > start) {
                    String pkg = inner.substring(start, i);
                    if (!pkg.contains("*") && !SpringStaticEval.containsPlaceholder(pkg)) {
                        refs.add(new XmlValueTagPackageReference(valueTag,
                                TextRange.from(contentOffset + start, i - start), pkg));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }

    private static PsiReference @NotNull [] buildXmlSingleClassReference(@NotNull XmlAttributeValue attrValue,
                                                                         @NotNull TextRange valueRange,
                                                                         @NotNull String inner) {
        TextRange trimmed = MapperXmlSupport.trimmedRange(valueRange, inner);
        if (trimmed == null) return PsiReference.EMPTY_ARRAY;
        return new PsiReference[]{
                new XmlMapperClassReference(attrValue, trimmed, trimmed.substring(attrValue.getText()))
        };
    }

    private static PsiReference @NotNull [] buildXmlClassListReferences(@NotNull XmlAttributeValue attrValue,
                                                                        @NotNull TextRange valueRange,
                                                                        @NotNull String inner) {
        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            if (i == inner.length() || inner.charAt(i) == ',' || inner.charAt(i) == ';') {
                int s = start;
                int e = i;
                while (s < e && Character.isWhitespace(inner.charAt(s))) s++;
                while (e > s && Character.isWhitespace(inner.charAt(e - 1))) e--;
                if (e > s) {
                    String fqn = inner.substring(s, e);
                    if (!SpringStaticEval.containsPlaceholder(fqn)) {
                        refs.add(new XmlMapperClassReference(attrValue,
                                TextRange.from(valueRange.getStartOffset() + s, e - s), fqn));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }

    private static PsiReference @NotNull [] buildXmlPackageListReferences(@NotNull XmlAttributeValue attrValue,
                                                                          @NotNull TextRange valueRange,
                                                                          @NotNull String inner) {
        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            boolean delim = i == inner.length()
                    || inner.charAt(i) == ','
                    || inner.charAt(i) == ';'
                    || Character.isWhitespace(inner.charAt(i));
            if (delim) {
                if (i > start) {
                    String pkg = inner.substring(start, i);
                    if (!pkg.contains("*") && !SpringStaticEval.containsPlaceholder(pkg)) {
                        refs.add(new XmlPackageReference(attrValue,
                                TextRange.from(valueRange.getStartOffset() + start, i - start), pkg));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }

    private static boolean isMapperScanPackageLiteral(@NotNull PsiLiteralExpression literal) {
        PsiNameValuePair pair = PsiTreeUtil.getParentOfType(literal, PsiNameValuePair.class);
        if (pair == null) return false;
        String name = pair.getName();
        if (name != null && !"value".equals(name) && !"basePackages".equals(name)) {
            return false;
        }
        PsiAnnotation ann = PsiTreeUtil.getParentOfType(pair, PsiAnnotation.class);
        if (ann == null) return false;
        String qn = ann.getQualifiedName();
        return SpringMyBatisConfigIndex.MAPPER_SCAN.equals(qn)
                || SpringMyBatisConfigIndex.TK_MAPPER_SCAN.equals(qn);
    }

    private static boolean isProgrammaticTypeAliasesPackageLiteral(@NotNull PsiLiteralExpression literal) {
        PsiExpressionList argList = PsiTreeUtil.getParentOfType(literal, PsiExpressionList.class);
        if (argList == null || !(argList.getParent() instanceof PsiMethodCallExpression)) {
            return false;
        }
        PsiMethodCallExpression call = (PsiMethodCallExpression) argList.getParent();
        if (!"setTypeAliasesPackage".equals(call.getMethodExpression().getReferenceName())) {
            return false;
        }
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        PsiType receiverType = qualifier != null ? qualifier.getType() : null;
        return ProgrammaticMyBatisConfigExtractor.isSqlSessionFactoryBeanType(receiverType);
    }

    private static boolean isProgrammaticMapperScannerBasePackageLiteral(@NotNull PsiLiteralExpression literal) {
        PsiExpressionList argList = PsiTreeUtil.getParentOfType(literal, PsiExpressionList.class);
        if (argList == null || !(argList.getParent() instanceof PsiMethodCallExpression)) {
            return false;
        }
        PsiMethodCallExpression call = (PsiMethodCallExpression) argList.getParent();
        if (!"setBasePackage".equals(call.getMethodExpression().getReferenceName())) {
            return false;
        }
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        PsiType receiverType = qualifier != null ? qualifier.getType() : null;
        return ProgrammaticMyBatisConfigExtractor.isMapperScannerConfigurerType(receiverType);
    }

    private static boolean isProgrammaticRegistryPackageLiteral(@NotNull PsiLiteralExpression literal) {
        PsiExpressionList argList = PsiTreeUtil.getParentOfType(literal, PsiExpressionList.class);
        if (argList == null || !(argList.getParent() instanceof PsiMethodCallExpression)) {
            return false;
        }
        PsiMethodCallExpression call = (PsiMethodCallExpression) argList.getParent();
        if (!"registerAliases".equals(call.getMethodExpression().getReferenceName())) {
            return false;
        }
        PsiExpression[] args = argList.getExpressions();
        if (args.length < 1 || args[0] != literal) return false;
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        PsiType receiverType = qualifier != null ? qualifier.getType() : null;
        return ProgrammaticMyBatisConfigExtractor.isTypeAliasRegistryType(receiverType);
    }

    private static boolean isProgrammaticRegistryClassFqnLiteral(@NotNull PsiLiteralExpression literal) {
        PsiExpressionList argList = PsiTreeUtil.getParentOfType(literal, PsiExpressionList.class);
        if (argList == null || !(argList.getParent() instanceof PsiMethodCallExpression)) {
            return false;
        }
        PsiMethodCallExpression call = (PsiMethodCallExpression) argList.getParent();
        if (!"registerAlias".equals(call.getMethodExpression().getReferenceName())) {
            return false;
        }
        PsiExpression[] args = argList.getExpressions();
        if (args.length != 2 || args[1] != literal) return false;
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        PsiType receiverType = qualifier != null ? qualifier.getType() : null;
        return ProgrammaticMyBatisConfigExtractor.isTypeAliasRegistryType(receiverType);
    }

    private static PsiReference @NotNull [] buildJavaPackageListReferences(@NotNull PsiLiteralExpression literal) {
        TextRange valueRange = ElementManipulators.getValueTextRange(literal);
        if (valueRange.isEmpty()) return PsiReference.EMPTY_ARRAY;
        String inner = valueRange.substring(literal.getText());
        List<PsiReference> refs = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= inner.length(); i++) {
            boolean delim = i == inner.length()
                    || inner.charAt(i) == ','
                    || inner.charAt(i) == ';'
                    || Character.isWhitespace(inner.charAt(i));
            if (delim) {
                if (i > start) {
                    String pkg = inner.substring(start, i);
                    if (!pkg.contains("*") && !pkg.contains("${") && !pkg.contains("#{")) {
                        refs.add(new JavaPackageLiteralReference(
                                literal,
                                TextRange.from(valueRange.getStartOffset() + start, i - start),
                                pkg));
                    }
                }
                start = i + 1;
            }
        }
        return refs.toArray(PsiReference.EMPTY_ARRAY);
    }
}
