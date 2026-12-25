package org.mybatis.openhelper.spring;

import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Shared conservative static-analysis helpers for Spring / MyBatis Java configuration:
 * profile/conditional gate checks, control-flow conditionality checks, effectively-constant
 * local/field resolution, and uncommitted-document fail-closed tracking.
 */
final class SpringStaticEval {
    static final String BEAN_ANNOTATION = "org.springframework.context.annotation.Bean";
    static final String PROFILE_ANNOTATION = "org.springframework.context.annotation.Profile";
    static final String CONDITIONAL_ANNOTATION = "org.springframework.context.annotation.Conditional";
    static final String BOOT_CONDITIONAL_PREFIX = "org.springframework.boot.autoconfigure.condition.ConditionalOn";
    static final String CONDITIONAL_ON_BEAN = "org.springframework.boot.autoconfigure.condition.ConditionalOnBean";
    static final String CONDITIONAL_ON_SINGLE_CANDIDATE =
            "org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate";
    static final String VALUE_ANNOTATION = "org.springframework.beans.factory.annotation.Value";

    private static final Set<String> TEST_METHOD_ANNOTATIONS = Set.of(
            "org.junit.jupiter.api.Test",
            "org.junit.Test",
            "org.junit.jupiter.params.ParameterizedTest",
            "org.junit.jupiter.api.RepeatedTest",
            "org.junit.jupiter.api.BeforeEach",
            "org.junit.Before"
    );

    static final class StaticResult<T> {
        final @Nullable T value;
        final boolean uncertain;

        private StaticResult(@Nullable T value, boolean uncertain) {
            this.value = value;
            this.uncertain = uncertain;
        }

        static <T> StaticResult<T> known(@Nullable T value) {
            return new StaticResult<>(value, false);
        }

        static <T> StaticResult<T> uncertain() {
            return new StaticResult<>(null, true);
        }
    }

    private SpringStaticEval() {}

    static boolean isTestMethod(@NotNull PsiModifierListOwner owner) {
        for (PsiAnnotation ann : owner.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && TEST_METHOD_ANNOTATIONS.contains(qn)) return true;
        }
        return false;
    }

    /**
     * Returns whether an element or any of its enclosing classes is gated by Spring
     * {@code @Profile}, {@code @Conditional}, or Spring Boot {@code @ConditionalOn*}
     * (directly or via composed meta-annotations).
     */
    static boolean isProfileOrConditionalGated(@NotNull PsiModifierListOwner owner) {
        if (hasProfileOrConditionalAnnotation(owner, new HashSet<>(), 0)) return true;
        PsiClass enclosing = owner instanceof PsiClass
                ? ((PsiClass) owner).getContainingClass()
                : PsiTreeUtil.getParentOfType(owner, PsiClass.class);
        while (enclosing != null) {
            if (hasProfileOrConditionalAnnotation(enclosing, new HashSet<>(), 0)) return true;
            enclosing = enclosing.getContainingClass();
        }
        return false;
    }

    /**
     * Returns whether an injection site (or its enclosing method/classes) is gated by
     * {@code @ConditionalOnBean} or {@code @ConditionalOnSingleCandidate} (directly or via meta-annotation).
     */
    static boolean isBeanExistenceConditionGated(@NotNull PsiElement element) {
        PsiModifierListOwner owner = element instanceof PsiModifierListOwner
                ? (PsiModifierListOwner) element
                : PsiTreeUtil.getParentOfType(element, PsiModifierListOwner.class);
        while (owner != null) {
            if (hasAnnotationOrMeta(owner, CONDITIONAL_ON_BEAN)
                    || hasAnnotationOrMeta(owner, CONDITIONAL_ON_SINGLE_CANDIDATE)) {
                return true;
            }
            if (owner instanceof PsiParameter) {
                PsiElement scope = ((PsiParameter) owner).getDeclarationScope();
                owner = scope instanceof PsiModifierListOwner ? (PsiModifierListOwner) scope : null;
            } else if (owner instanceof PsiClass) {
                owner = ((PsiClass) owner).getContainingClass();
            } else {
                owner = PsiTreeUtil.getParentOfType(owner, PsiClass.class);
            }
        }
        return false;
    }

    private static boolean hasProfileOrConditionalAnnotation(@NotNull PsiModifierListOwner owner,
                                                             @NotNull Set<String> visited,
                                                             int depth) {
        if (depth > 4) return false;
        for (PsiAnnotation ann : owner.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (isGateAnnotationFqn(qn)) return true;
            if (qn != null && !visited.add(qn)) continue;
            PsiClass resolved = ann.resolveAnnotationType();
            if (resolved != null && hasProfileOrConditionalAnnotation(resolved, visited, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGateAnnotationFqn(@Nullable String qn) {
        if (qn == null) return false;
        return PROFILE_ANNOTATION.equals(qn)
                || CONDITIONAL_ANNOTATION.equals(qn)
                || qn.startsWith(BOOT_CONDITIONAL_PREFIX);
    }

    static boolean hasAnnotationOrMeta(@NotNull PsiModifierListOwner owner, @NotNull String targetFqn) {
        return hasAnnotationOrMeta(owner, targetFqn, new HashSet<>(), 0);
    }

    private static boolean hasAnnotationOrMeta(@NotNull PsiModifierListOwner owner,
                                               @NotNull String targetFqn,
                                               @NotNull Set<String> visited,
                                               int depth) {
        if (depth > 4) return false;
        for (PsiAnnotation ann : owner.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (targetFqn.equals(qn)) return true;
            if (qn != null && !visited.add(qn)) continue;
            PsiClass resolved = ann.resolveAnnotationType();
            if (resolved != null && hasAnnotationOrMeta(resolved, targetFqn, visited, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether {@code element} inside {@code scopeRoot} is conditionally executed
     * (inside if/switch/loop/catch/ternary/nested lambda/anonymous class or after a conditional return).
     */
    static boolean isConditionallyExecuted(@NotNull PsiElement element, @NotNull PsiElement scopeRoot) {
        PsiElement current = element;
        while (current != null && current != scopeRoot) {
            PsiElement parent = current.getParent();
            if (parent == null) break;
            if (parent instanceof PsiIfStatement
                    || parent instanceof PsiSwitchStatement
                    || parent instanceof PsiSwitchExpression
                    || parent instanceof PsiForStatement
                    || parent instanceof PsiForeachStatement
                    || parent instanceof PsiWhileStatement
                    || parent instanceof PsiDoWhileStatement
                    || parent instanceof PsiCatchSection
                    || parent instanceof PsiConditionalExpression
                    || parent instanceof PsiLambdaExpression
                    || parent instanceof PsiAnonymousClass) {
                return true;
            }
            if (parent instanceof PsiCodeBlock && current instanceof PsiStatement) {
                if (hasPrecedingConditionalReturn((PsiCodeBlock) parent, (PsiStatement) current)) {
                    return true;
                }
            }
            current = parent;
        }
        return false;
    }

    private static boolean hasPrecedingConditionalReturn(@NotNull PsiCodeBlock block, @NotNull PsiStatement targetStmt) {
        for (PsiStatement stmt : block.getStatements()) {
            if (stmt == targetStmt) break;
            if (stmt instanceof PsiIfStatement || stmt instanceof PsiSwitchStatement) {
                if (containsDirectReturn(stmt)) return true;
            }
        }
        return false;
    }

    private static boolean containsDirectReturn(@NotNull PsiElement root) {
        for (PsiReturnStatement ret : PsiTreeUtil.findChildrenOfType(root, PsiReturnStatement.class)) {
            PsiElement cur = ret.getParent();
            boolean nested = false;
            while (cur != null && cur != root) {
                if (cur instanceof PsiLambdaExpression || cur instanceof PsiAnonymousClass || cur instanceof PsiMethod) {
                    nested = true;
                    break;
                }
                cur = cur.getParent();
            }
            if (!nested) return true;
        }
        return false;
    }

    @NotNull
    static List<PsiReturnStatement> directReturnStatements(@NotNull PsiCodeBlock body) {
        List<PsiReturnStatement> out = new ArrayList<>();
        for (PsiReturnStatement ret : PsiTreeUtil.findChildrenOfType(body, PsiReturnStatement.class)) {
            PsiElement cur = ret.getParent();
            boolean nested = false;
            while (cur != null && cur != body) {
                if (cur instanceof PsiLambdaExpression || cur instanceof PsiAnonymousClass || cur instanceof PsiMethod) {
                    nested = true;
                    break;
                }
                cur = cur.getParent();
            }
            if (!nested) out.add(ret);
        }
        out.sort(Comparator.comparingInt(PsiElement::getTextOffset));
        return out;
    }

    /**
     * Collects method calls directly inside {@code scopeRoot}, excluding calls inside nested lambdas,
     * anonymous classes, or inner methods.
     */
    @NotNull
    static List<PsiMethodCallExpression> directMethodCalls(@NotNull PsiElement scopeRoot) {
        List<PsiMethodCallExpression> out = new ArrayList<>();
        if (scopeRoot instanceof PsiMethodCallExpression) {
            out.add((PsiMethodCallExpression) scopeRoot);
        }
        for (PsiMethodCallExpression call : PsiTreeUtil.findChildrenOfType(scopeRoot, PsiMethodCallExpression.class)) {
            PsiElement cur = call.getParent();
            boolean nested = false;
            while (cur != null && cur != scopeRoot) {
                if (cur instanceof PsiLambdaExpression || cur instanceof PsiAnonymousClass || cur instanceof PsiMethod) {
                    nested = true;
                    break;
                }
                cur = cur.getParent();
            }
            if (!nested) out.add(call);
        }
        out.sort(Comparator.comparingInt(PsiElement::getTextOffset));
        return out;
    }

    static boolean isVariableEscapingAsArgument(@NotNull PsiVariable var, @NotNull PsiElement scopeRoot) {
        for (PsiMethodCallExpression call : directMethodCalls(scopeRoot)) {
            for (PsiExpression arg : call.getArgumentList().getExpressions()) {
                PsiExpression unwrapped = PsiUtil.skipParenthesizedExprDown(arg);
                if (unwrapped instanceof PsiReferenceExpression
                        && var.equals(((PsiReferenceExpression) unwrapped).resolve())) {
                    return true;
                }
            }
        }
        return false;
    }

    @NotNull
    static StaticResult<String> resolveStaticString(@Nullable PsiExpression rawExpr,
                                                    @NotNull PsiElement scopeRoot,
                                                    @NotNull Set<VirtualFile> trackedJavaFiles,
                                                    @NotNull FileDocumentManager fdm,
                                                    @NotNull PsiDocumentManager psiDocManager,
                                                    @NotNull Set<PsiElement> visited) {
        PsiExpression expr = PsiUtil.skipParenthesizedExprDown(rawExpr);
        if (expr == null) return StaticResult.uncertain();

        if (expr instanceof PsiLiteralExpression) {
            Object val = ((PsiLiteralExpression) expr).getValue();
            if (val == null && "null".equals(expr.getText().trim())) {
                return StaticResult.known(null);
            }
            if (val instanceof String) {
                return StaticResult.known((String) val);
            }
            return StaticResult.uncertain();
        }

        if (expr instanceof PsiTypeCastExpression) {
            return resolveStaticString(((PsiTypeCastExpression) expr).getOperand(),
                    scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
        }

        if (expr instanceof PsiPolyadicExpression) {
            PsiPolyadicExpression poly = (PsiPolyadicExpression) expr;
            if (poly.getOperationTokenType() != JavaTokenType.PLUS) {
                return StaticResult.uncertain();
            }
            StringBuilder sb = new StringBuilder();
            for (PsiExpression op : poly.getOperands()) {
                StaticResult<String> part = resolveStaticString(
                        op, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                if (part.uncertain || part.value == null) return StaticResult.uncertain();
                sb.append(part.value);
            }
            return StaticResult.known(sb.toString());
        }

        if (expr instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) expr).resolve();
            if (target == null || !visited.add(target)) return StaticResult.uncertain();
            try {
                if (isElementInUncommittedFile(target, trackedJavaFiles, fdm, psiDocManager)) {
                    return StaticResult.uncertain();
                }
                if (target instanceof PsiField) {
                    PsiField field = (PsiField) target;
                    if (!field.hasModifierProperty(PsiModifier.FINAL)) return StaticResult.uncertain();
                    if (field.getAnnotation(VALUE_ANNOTATION) != null) return StaticResult.uncertain();
                    PsiExpression init = field.getInitializer();
                    if (init == null) {
                        // Compiled/library constant fields have no PSI initializer; fall back to
                        // the platform constant evaluator (e.g. constant-pool String values).
                        Object constant = JavaPsiFacade.getInstance(field.getProject())
                                .getConstantEvaluationHelper().computeConstantExpression(expr);
                        return constant instanceof String
                                ? StaticResult.known((String) constant)
                                : StaticResult.uncertain();
                    }
                    return resolveStaticString(init, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
                if (target instanceof PsiLocalVariable) {
                    PsiLocalVariable local = (PsiLocalVariable) target;
                    PsiExpression init = local.getInitializer();
                    if (init == null || !isEffectivelyConstantLocal(local, scopeRoot)) {
                        return StaticResult.uncertain();
                    }
                    return resolveStaticString(init, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
            } finally {
                visited.remove(target);
            }
        }
        return StaticResult.uncertain();
    }

    @NotNull
    static StaticResult<String> resolveStaticClassFqn(@Nullable PsiExpression rawExpr,
                                                      @NotNull PsiElement scopeRoot,
                                                      @NotNull Set<VirtualFile> trackedJavaFiles,
                                                      @NotNull FileDocumentManager fdm,
                                                      @NotNull PsiDocumentManager psiDocManager,
                                                      @NotNull Set<PsiElement> visited) {
        PsiExpression expr = PsiUtil.skipParenthesizedExprDown(rawExpr);
        if (expr == null) return StaticResult.uncertain();

        if (expr instanceof PsiLiteralExpression && "null".equals(expr.getText().trim())) {
            return StaticResult.known(null);
        }

        if (expr instanceof PsiTypeCastExpression) {
            return resolveStaticClassFqn(((PsiTypeCastExpression) expr).getOperand(),
                    scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
        }

        if (expr instanceof PsiClassObjectAccessExpression) {
            PsiType type = ((PsiClassObjectAccessExpression) expr).getOperand().getType();
            PsiClass cls = PsiUtil.resolveClassInType(type);
            if (cls == null || cls.getQualifiedName() == null) return StaticResult.uncertain();
            return StaticResult.known(cls.getQualifiedName());
        }

        if (expr instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) expr).resolve();
            if (target == null || !visited.add(target)) return StaticResult.uncertain();
            try {
                if (isElementInUncommittedFile(target, trackedJavaFiles, fdm, psiDocManager)) {
                    return StaticResult.uncertain();
                }
                if (target instanceof PsiField) {
                    PsiField field = (PsiField) target;
                    if (!field.hasModifierProperty(PsiModifier.FINAL)) return StaticResult.uncertain();
                    if (field.getAnnotation(VALUE_ANNOTATION) != null) return StaticResult.uncertain();
                    return resolveStaticClassFqn(field.getInitializer(), scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
                if (target instanceof PsiLocalVariable) {
                    PsiLocalVariable local = (PsiLocalVariable) target;
                    if (local.getInitializer() == null || !isEffectivelyConstantLocal(local, scopeRoot)) {
                        return StaticResult.uncertain();
                    }
                    return resolveStaticClassFqn(local.getInitializer(), scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
            } finally {
                visited.remove(target);
            }
        }
        return StaticResult.uncertain();
    }

    @NotNull
    static StaticResult<List<String>> resolveStaticClassList(@NotNull PsiExpression[] args,
                                                             @NotNull PsiElement scopeRoot,
                                                             @NotNull Set<VirtualFile> trackedJavaFiles,
                                                             @NotNull FileDocumentManager fdm,
                                                             @NotNull PsiDocumentManager psiDocManager,
                                                             @NotNull Set<PsiElement> visited) {
        if (args.length == 1) {
            PsiExpression single = PsiUtil.skipParenthesizedExprDown(args[0]);
            if (single instanceof PsiLiteralExpression && "null".equals(single.getText().trim())) {
                return StaticResult.known(Collections.emptyList());
            }
            if (single != null && single.getType() instanceof PsiArrayType) {
                return resolveStaticClassArrayExpr(single, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
            }
        }

        List<String> fqns = new ArrayList<>();
        for (PsiExpression arg : args) {
            StaticResult<String> one = resolveStaticClassFqn(
                    arg, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
            if (one.uncertain || one.value == null) return StaticResult.uncertain();
            fqns.add(one.value);
        }
        return StaticResult.known(fqns);
    }

    @NotNull
    private static StaticResult<List<String>> resolveStaticClassArrayExpr(@Nullable PsiExpression rawExpr,
                                                                          @NotNull PsiElement scopeRoot,
                                                                          @NotNull Set<VirtualFile> trackedJavaFiles,
                                                                          @NotNull FileDocumentManager fdm,
                                                                          @NotNull PsiDocumentManager psiDocManager,
                                                                          @NotNull Set<PsiElement> visited) {
        PsiExpression expr = PsiUtil.skipParenthesizedExprDown(rawExpr);
        if (expr == null) return StaticResult.uncertain();

        if (expr instanceof PsiNewExpression) {
            PsiArrayInitializerExpression init = ((PsiNewExpression) expr).getArrayInitializer();
            if (init == null) return StaticResult.uncertain();
            return resolveStaticClassArrayInit(init, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
        }
        if (expr instanceof PsiArrayInitializerExpression) {
            return resolveStaticClassArrayInit((PsiArrayInitializerExpression) expr,
                    scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
        }
        if (expr instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) expr).resolve();
            if (target == null || !visited.add(target)) return StaticResult.uncertain();
            try {
                if (isElementInUncommittedFile(target, trackedJavaFiles, fdm, psiDocManager)) {
                    return StaticResult.uncertain();
                }
                if (target instanceof PsiField) {
                    PsiField field = (PsiField) target;
                    if (!field.hasModifierProperty(PsiModifier.FINAL)) return StaticResult.uncertain();
                    if (field.getAnnotation(VALUE_ANNOTATION) != null) return StaticResult.uncertain();
                    if (isArrayVariableMutated(field, field.getContainingFile())) return StaticResult.uncertain();
                    return resolveStaticClassArrayExpr(field.getInitializer(),
                            scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
                if (target instanceof PsiLocalVariable) {
                    PsiLocalVariable local = (PsiLocalVariable) target;
                    if (local.getInitializer() == null || !isEffectivelyConstantLocal(local, scopeRoot)) {
                        return StaticResult.uncertain();
                    }
                    if (isArrayVariableMutated(local, scopeRoot)) return StaticResult.uncertain();
                    return resolveStaticClassArrayExpr(local.getInitializer(),
                            scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                }
            } finally {
                visited.remove(target);
            }
        }
        return StaticResult.uncertain();
    }

    @NotNull
    private static StaticResult<List<String>> resolveStaticClassArrayInit(@NotNull PsiArrayInitializerExpression init,
                                                                          @NotNull PsiElement scopeRoot,
                                                                          @NotNull Set<VirtualFile> trackedJavaFiles,
                                                                          @NotNull FileDocumentManager fdm,
                                                                          @NotNull PsiDocumentManager psiDocManager,
                                                                          @NotNull Set<PsiElement> visited) {
        List<String> fqns = new ArrayList<>();
        for (PsiExpression item : init.getInitializers()) {
            StaticResult<String> one = resolveStaticClassFqn(
                    item, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
            if (one.uncertain || one.value == null) return StaticResult.uncertain();
            fqns.add(one.value);
        }
        return StaticResult.known(fqns);
    }

    @NotNull
    static StaticResult<List<String>> resolveStaticMapperLocations(@NotNull PsiExpression[] args,
                                                                   @NotNull PsiElement scopeRoot,
                                                                   @NotNull Set<VirtualFile> trackedJavaFiles,
                                                                   @NotNull FileDocumentManager fdm,
                                                                   @NotNull PsiDocumentManager psiDocManager,
                                                                   @NotNull Set<PsiElement> visited) {
        List<String> patterns = new ArrayList<>();
        for (PsiExpression rawArg : args) {
            StaticResult<List<String>> one = resolveSingleResourceArg(
                    rawArg, scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
            if (one.uncertain || one.value == null) return StaticResult.uncertain();
            patterns.addAll(one.value);
        }
        return StaticResult.known(patterns);
    }

    @NotNull
    private static StaticResult<List<String>> resolveSingleResourceArg(@Nullable PsiExpression rawExpr,
                                                                       @NotNull PsiElement scopeRoot,
                                                                       @NotNull Set<VirtualFile> trackedJavaFiles,
                                                                       @NotNull FileDocumentManager fdm,
                                                                       @NotNull PsiDocumentManager psiDocManager,
                                                                       @NotNull Set<PsiElement> visited) {
        PsiExpression expr = PsiUtil.skipParenthesizedExprDown(rawExpr);
        if (expr == null) return StaticResult.uncertain();

        if (expr instanceof PsiMethodCallExpression) {
            PsiMethodCallExpression call = (PsiMethodCallExpression) expr;
            String name = call.getMethodExpression().getReferenceName();
            if ("getResources".equals(name) || "getResource".equals(name)) {
                PsiExpression[] callArgs = call.getArgumentList().getExpressions();
                if (callArgs.length == 1) {
                    StaticResult<String> pattern = resolveStaticString(
                            callArgs[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                    if (!pattern.uncertain && pattern.value != null && !pattern.value.isBlank()
                            && !containsPlaceholder(pattern.value)) {
                        return StaticResult.known(Collections.singletonList(pattern.value.trim()));
                    }
                }
            }
            return StaticResult.uncertain();
        }

        if (expr instanceof PsiNewExpression) {
            PsiArrayInitializerExpression init = ((PsiNewExpression) expr).getArrayInitializer();
            if (init != null) {
                return resolveStaticMapperLocations(
                        init.getInitializers(), scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
            }
            return StaticResult.uncertain();
        }

        if (expr instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) expr).resolve();
            if (target instanceof PsiLocalVariable && visited.add(target)) {
                try {
                    PsiLocalVariable local = (PsiLocalVariable) target;
                    if (local.getInitializer() != null && isEffectivelyConstantLocal(local, scopeRoot)) {
                        return resolveSingleResourceArg(local.getInitializer(),
                                scopeRoot, trackedJavaFiles, fdm, psiDocManager, visited);
                    }
                } finally {
                    visited.remove(target);
                }
            }
        }
        return StaticResult.uncertain();
    }

    static boolean isEffectivelyConstantLocal(@NotNull PsiLocalVariable local, @NotNull PsiElement scopeRoot) {
        PsiElement searchRoot;
        if (PsiTreeUtil.isAncestor(scopeRoot, local, false)) {
            searchRoot = scopeRoot;
        } else {
            PsiMethod enclosingMethod = PsiTreeUtil.getParentOfType(local, PsiMethod.class);
            searchRoot = enclosingMethod != null && enclosingMethod.getBody() != null
                    ? enclosingMethod.getBody()
                    : PsiTreeUtil.getParentOfType(local, PsiCodeBlock.class);
        }
        if (searchRoot == null) return false;
        if (isConditionallyExecuted(local, searchRoot)) return false;
        for (PsiAssignmentExpression assign : PsiTreeUtil.findChildrenOfType(searchRoot, PsiAssignmentExpression.class)) {
            PsiExpression lhs = PsiUtil.skipParenthesizedExprDown(assign.getLExpression());
            if (lhs instanceof PsiReferenceExpression && local.equals(((PsiReferenceExpression) lhs).resolve())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Conservatively detects indexed writes such as {@code arr[0] = Other.class} to a local or field
     * array variable; such arrays are not effectively constant.
     */
    static boolean isArrayVariableMutated(@NotNull PsiVariable var, @Nullable PsiElement searchRoot) {
        if (searchRoot == null) return true;
        for (PsiAssignmentExpression assign : PsiTreeUtil.findChildrenOfType(searchRoot, PsiAssignmentExpression.class)) {
            PsiExpression lhs = PsiUtil.skipParenthesizedExprDown(assign.getLExpression());
            if (!(lhs instanceof PsiArrayAccessExpression)) continue;
            PsiExpression arr = PsiUtil.skipParenthesizedExprDown(((PsiArrayAccessExpression) lhs).getArrayExpression());
            if (arr instanceof PsiReferenceExpression && var.equals(((PsiReferenceExpression) arr).resolve())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether {@code var} is locally aliased to another variable (either initialized from it,
     * assigned from/to it, or another local variable is initialized from it) inside {@code scopeRoot}.
     * Used to fail closed when a config object could be mutated through an untracked alias.
     */
    static boolean isVariableAliased(@NotNull PsiVariable var, @NotNull PsiElement scopeRoot) {
        if (var instanceof PsiLocalVariable) {
            PsiExpression selfInit = PsiUtil.skipParenthesizedExprDown(((PsiLocalVariable) var).getInitializer());
            if (selfInit instanceof PsiReferenceExpression) {
                PsiElement resolved = ((PsiReferenceExpression) selfInit).resolve();
                if (resolved instanceof PsiLocalVariable && !resolved.equals(var)) return true;
            }
        }
        for (PsiLocalVariable local : PsiTreeUtil.findChildrenOfType(scopeRoot, PsiLocalVariable.class)) {
            if (local.equals(var)) continue;
            PsiExpression init = PsiUtil.skipParenthesizedExprDown(local.getInitializer());
            if (isReferenceToLocalVariable(init, var)) return true;
        }
        for (PsiAssignmentExpression assign : PsiTreeUtil.findChildrenOfType(scopeRoot, PsiAssignmentExpression.class)) {
            PsiExpression lhs = PsiUtil.skipParenthesizedExprDown(assign.getLExpression());
            PsiExpression rhs = PsiUtil.skipParenthesizedExprDown(assign.getRExpression());
            if (lhs instanceof PsiReferenceExpression) {
                PsiElement lt = ((PsiReferenceExpression) lhs).resolve();
                if (var.equals(lt)) return true;
                if (lt instanceof PsiLocalVariable && isReferenceToLocalVariable(rhs, var)) return true;
            }
        }
        return false;
    }

    private static boolean isReferenceToLocalVariable(@Nullable PsiExpression expr, @NotNull PsiVariable target) {
        PsiExpression cur = PsiUtil.skipParenthesizedExprDown(expr);
        if (!(cur instanceof PsiReferenceExpression)) return false;
        PsiElement resolved = ((PsiReferenceExpression) cur).resolve();
        return resolved instanceof PsiLocalVariable && resolved.equals(target);
    }

    static boolean isElementInUncommittedFile(@NotNull PsiElement target,
                                              @NotNull Set<VirtualFile> trackedJavaFiles,
                                              @NotNull FileDocumentManager fdm,
                                              @NotNull PsiDocumentManager psiDocManager) {
        PsiFile file = target.getContainingFile();
        if (file == null) return false;
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return false;
        if (vf.getFileType() == JavaFileType.INSTANCE && target.getManager().isInProject(target)) {
            trackedJavaFiles.add(vf);
        }
        Document doc = fdm.getCachedDocument(vf);
        return doc != null && psiDocManager.isUncommited(doc);
    }

    static boolean containsPlaceholder(@NotNull String value) {
        return value.contains("${") || value.contains("#{");
    }

    @Nullable
    static String normalizeSuperType(@Nullable String fqn) {
        if (fqn == null || fqn.isBlank() || "java.lang.Object".equals(fqn)) return null;
        return fqn.trim();
    }
}
