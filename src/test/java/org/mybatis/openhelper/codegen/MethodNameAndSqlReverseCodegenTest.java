package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

/**
 * End-to-end IDEA 2021.1 fixture tests for:
 * <ul>
 *   <li>Method-name SQL &amp; Java parameter/return-type derivation</li>
 *   <li>SQL reverse generation into mapper methods, XML statements, {@code <resultMap>}, and Java models</li>
 *   <li>Safe diff preview, cancel-without-mutation, overwrite refusal, and optimistic drift protection</li>
 * </ul>
 */
public class MethodNameAndSqlReverseCodegenTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.math; public class BigDecimal {}");
        myFixture.addClass("package java.time; public class LocalDateTime {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
        myFixture.addClass("package javax.persistence; public @interface Table { String name() default \"\"; }");
        myFixture.addClass("package javax.persistence; public @interface Id {}");

        myFixture.addClass("package demo;\n"
                + "import javax.persistence.Id;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"users\")\n"
                + "public class User {\n"
                + "  @Id private Long id;\n"
                + "  private String userName;\n"
                + "  private String email;\n"
                + "  private Integer status;\n"
                + "  private Integer age;\n"
                + "  private Long orderId;\n"
                + "}\n");

        myFixture.addFileToProject("db/schema.sql",
                "CREATE TABLE users (\n"
                        + "  id BIGINT PRIMARY KEY AUTO_INCREMENT COMMENT 'user primary key',\n"
                        + "  user_name VARCHAR(64) NOT NULL,\n"
                        + "  email VARCHAR(128),\n"
                        + "  status INT NOT NULL DEFAULT 1,\n"
                        + "  age INT,\n"
                        + "  order_id BIGINT\n"
                        + ");\n"
                        + "CREATE TABLE orders (\n"
                        + "  id BIGINT PRIMARY KEY AUTO_INCREMENT,\n"
                        + "  user_id BIGINT NOT NULL,\n"
                        + "  amount DECIMAL(12, 2) NOT NULL,\n"
                        + "  created_at DATETIME\n"
                        + ");\n");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        } finally {
            super.tearDown();
        }
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testRegisteredCodegenActionsExist() {
        ActionManager am = ActionManager.getInstance();
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.Group"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.DeriveMethodQuery"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.ReverseFromSql"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.GenerateDdl"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.GenerateJoin"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.GenerateJoinJson"));
        assertNotNull(am.getAction("org.mybatis.openhelper.codegen.GeneratePaginationPreview"));
    }

    public void testMethodNameDerivationPositiveCasesAndActualFileEdits() {
        PsiFile javaFile = myFixture.addFileToProject("demo/UserMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface UserMapper {\n"
                        + "  void findById();\n"
                        + "  void findByStatusAndAgeGreaterThanEqualOrderByIdDesc();\n"
                        + "  void selectEmailByOrderIdIn();\n"
                        + "  void countByStatusAndEmailIsNotNull();\n"
                        + "  void existsByEmail();\n"
                        + "  void updateStatusById();\n"
                        + "  void deleteByStatusAndAgeBetween();\n"
                        + "  void findTop5ByStatusOrderByIdDesc();\n"
                        + "  void insertBatch();\n"
                        + "  List<User> findByUserNameContaining(@Param(\"kw\") String kw);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "</mapper>\n");

        // 1. findById() -> User findById(Long id); + SELECT ... WHERE id = #{id}
        openAt(javaFile, "findById", 2);
        IntentionAction derive = myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT);
        myFixture.launchAction(derive);

        GenerationPlan plan1 = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan1);
        assertEquals(2, plan1.changes.size());
        assertTrue(plan1.fullUnifiedDiff(), plan1.fullUnifiedDiff().contains("+"));

        assertTrue(javaFile.getText(), javaFile.getText().contains("User findById(Long id);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"findById\""));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("WHERE id = #{id}"));

        // 2. Multi-condition with >= and ORDER BY DESC
        openAt(javaFile, "findByStatusAndAgeGreaterThanEqualOrderByIdDesc", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains(
                "List<User> findByStatusAndAgeGreaterThanEqualOrderByIdDesc(@Param(\"status\") Integer status, @Param(\"age\") Integer age);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("status = #{status} AND age &gt;= #{age}"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("ORDER BY id DESC"));

        // 3. Single projected field + property containing "Or" ('orderId') + IN <foreach>
        openAt(javaFile, "selectEmailByOrderIdIn", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains(
                "List<String> selectEmailByOrderIdIn(@Param(\"orderIdList\") List<Long> orderIdList);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("resultType=\"java.lang.String\""));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("order_id IN"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("<foreach collection=\"orderIdList\""));

        // 4. count + IS NOT NULL (0 params for IS NOT NULL)
        openAt(javaFile, "countByStatusAndEmailIsNotNull", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("long countByStatusAndEmailIsNotNull(Integer status);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("SELECT COUNT(1)"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("email IS NOT NULL"));

        // 5. exists
        openAt(javaFile, "existsByEmail", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("boolean existsByEmail(String email);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("CASE WHEN COUNT(1) &gt; 0 THEN 1 ELSE 0 END"));

        // 6. update
        openAt(javaFile, "updateStatusById", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains(
                "int updateStatusById(@Param(\"status\") Integer status, @Param(\"id\") Long id);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("UPDATE users"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("SET status = #{status}"));

        // 7. delete with BETWEEN
        openAt(javaFile, "deleteByStatusAndAgeBetween", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains(
                "int deleteByStatusAndAgeBetween(@Param(\"status\") Integer status, @Param(\"ageStart\") Integer ageStart, @Param(\"ageEnd\") Integer ageEnd);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("age BETWEEN #{ageStart} AND #{ageEnd}"));

        // 8. Top5 with SQL_STANDARD dialect
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.SQL_STANDARD;
        openAt(javaFile, "findTop5ByStatusOrderByIdDesc", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("FETCH FIRST 5 ROWS ONLY"));

        // 9. insertBatch
        openAt(javaFile, "insertBatch", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("int insertBatch(@Param(\"list\") List<User> list);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("INSERT INTO users"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("#{item.userName}"));

        // 10. Existing declared signature with custom @Param("kw") is preserved, XML binds #{kw}
        openAt(javaFile, "findByUserNameContaining", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("List<User> findByUserNameContaining(@Param(\"kw\") String kw);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("user_name LIKE CONCAT('%', #{kw}, '%')"));

        // Verify resulting PSI files have zero syntax errors!
        assertFalse("Modified Java file must have no PSI errors", PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse("Modified XML file must have no PSI errors", PsiTreeUtil.hasErrorElements(xmlFile));
    }

    public void testMethodNameDerivationNegativeSafetyAndCancelPreview() {
        PsiFile javaFile = myFixture.addFileToProject("demo/SafeUserMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Select;\n"
                        + "public interface SafeUserMapper {\n"
                        + "  void findByUnknownField();\n"
                        + "  void deleteAll();\n"
                        + "  void updateAll();\n"
                        + "  void alreadyMapped();\n"
                        + "  @Select(\"SELECT 1\") int annotatedById();\n"
                        + "  void overloadedById(Long id);\n"
                        + "  void overloadedById(String email);\n"
                        + "  void findByStatus();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/SafeUserMapper.xml",
                "<mapper namespace=\"demo.SafeUserMapper\">\n"
                        + "  <select id=\"alreadyMapped\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "</mapper>\n");

        // All unsafe / ambiguous / already-mapped methods must decline the intention
        for (String name : new String[]{"findByUnknownField", "deleteAll", "updateAll", "alreadyMapped", "annotatedById", "overloadedById"}) {
            openAt(javaFile, name, 2);
            assertEmpty("Should decline method name derivation for " + name,
                    myFixture.filterAvailableIntentions(DeriveQueryFromMethodNameIntention.TEXT));
        }

        // Cancel preview on valid method 'findByStatus' -> zero file mutations!
        String javaBefore = javaFile.getText();
        String xmlBefore = xmlFile.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);

        openAt(javaFile, "findByStatus", 2);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));

        GenerationPlan preview = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull("Preview plan must still be recorded when cancelled", preview);
        assertTrue(preview.isApplicable());
        assertEquals("Java file must remain unchanged on preview cancel", javaBefore, javaFile.getText());
        assertEquals("XML file must remain unchanged on preview cancel", xmlBefore, xmlFile.getText());

        // Optimistic concurrency drift guard: edit Java file after plan built -> apply must refuse!
        PsiClass mapperClass = ((PsiJavaFile) javaFile).getClasses()[0];
        GenerationPlan newMethodPlan = MethodNameQueryDeriver.planForNewMethodName(mapperClass, "findByEmail");
        assertTrue(newMethodPlan.isApplicable());

        Document javaDoc = FileDocumentManager.getInstance().getDocument(javaFile.getVirtualFile());
        assertNotNull(javaDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            javaDoc.setText(javaDoc.getText() + "// concurrent edit\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(javaDoc);
        });
        SafeChangeApplier.ApplyResult driftResult = SafeChangeApplier.apply(getProject(), newMethodPlan);
        assertFalse("Apply must refuse when file drifted since preview", driftResult.applied);
        assertNotNull(driftResult.error);
        assertTrue(driftResult.error, driftResult.error.contains("changed since preview"));
        assertEquals("XML must not be touched when Java drift aborts plan", xmlBefore, xmlFile.getText());
    }

    public void testSqlReverseGenerationFullStackAndSelectToModelResultMap() {
        PsiFile mapperJava = myFixture.addFileToProject("demo/UserMapper.java",
                "package demo;\n"
                        + "public interface UserMapper {\n"
                        + "}\n");
        PsiFile mapperXml = myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "  <select id=\"findUserOrderReport\" resultType=\"java.util.Map\">\n"
                        + "    SELECT u.id, u.user_name AS display_name, o.amount, o.created_at\n"
                        + "    FROM users u JOIN orders o ON o.user_id = u.id\n"
                        + "  </select>\n"
                        + "  <select id=\"alreadyHasMap\" resultMap=\"existingMap\">\n"
                        + "    SELECT id, user_name FROM users\n"
                        + "  </select>\n"
                        + "  <resultMap id=\"existingMap\" type=\"demo.User\"><id property=\"id\" column=\"id\"/></resultMap>\n"
                        + "</mapper>\n");

        // 1. Reverse-generate from a standalone .sql file (SELECT JOIN + ? + :named + SUM aggregate) via Intention
        PsiFile querySql = myFixture.addFileToProject("queries/report.sql",
                "SELECT u.id, u.user_name, SUM(o.amount) AS total_amount\n"
                        + "FROM users u\n"
                        + "JOIN orders o ON o.user_id = u.id\n"
                        + "WHERE u.status = ? AND u.age > :minAge\n"
                        + "GROUP BY u.id, u.user_name;\n");

        openAt(querySql, "SELECT u.id", 3);
        IntentionAction sqlIntention = myFixture.findSingleIntention(GenerateFromSqlIntention.TEXT);
        myFixture.launchAction(sqlIntention);

        GenerationPlan sqlPlan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(sqlPlan);
        assertEquals("Should create DTO + modify Java mapper + modify XML mapper", 3, sqlPlan.changes.size());

        // Check newly created DTO file in demo/
        PsiFile createdDto = getPsiManager().findFile(
                myFixture.findFileInTempDir("demo/UsersWithOrdersDto.java"));
        assertNotNull("DTO file should be created in demo/", createdDto);
        String dtoText = createdDto.getText();
        assertTrue(dtoText, dtoText.contains("import java.math.BigDecimal;"));
        assertTrue(dtoText, dtoText.contains("private Long id;"));
        assertTrue(dtoText, dtoText.contains("private String userName;"));
        assertTrue(dtoText, dtoText.contains("private BigDecimal totalAmount;"));
        assertTrue(dtoText, dtoText.contains("public BigDecimal getTotalAmount()"));
        assertFalse("Generated DTO must have zero PSI errors", PsiTreeUtil.hasErrorElements(createdDto));

        // Check updated UserMapper.java
        String mapperText = mapperJava.getText();
        assertTrue(mapperText, mapperText.contains("List<UsersWithOrdersDto> selectUsersWithOrders("));
        assertTrue(mapperText, mapperText.contains("@Param(\"status\") Integer status"));
        assertTrue(mapperText, mapperText.contains("@Param(\"minAge\") Integer minAge"));
        assertFalse("Updated UserMapper.java must have zero PSI errors", PsiTreeUtil.hasErrorElements(mapperJava));

        // Check updated UserMapper.xml (resultMap + select with #{status}, #{minAge}, &gt;)
        String xmlText = mapperXml.getText();
        assertTrue(xmlText, xmlText.contains("<resultMap id=\"usersWithOrdersDtoResultMap\" type=\"demo.UsersWithOrdersDto\">"));
        assertTrue(xmlText, xmlText.contains("<id property=\"id\" column=\"id\"/>"));
        assertTrue(xmlText, xmlText.contains("<result property=\"userName\" column=\"user_name\"/>"));
        assertTrue(xmlText, xmlText.contains("<result property=\"totalAmount\" column=\"total_amount\"/>"));
        assertTrue(xmlText, xmlText.contains("id=\"selectUsersWithOrders\" resultMap=\"usersWithOrdersDtoResultMap\""));
        assertTrue(xmlText, xmlText.contains("u.status = #{status} AND u.age &gt; #{minAge}"));
        assertFalse("Updated UserMapper.xml must have zero PSI errors", PsiTreeUtil.hasErrorElements(mapperXml));

        // 2. Reverse-generate INSERT statement -> infers column types from DDL, no unused DTO/resultMap
        PsiClass mapperCls = ((PsiJavaFile) mapperJava).getClasses()[0];
        GenerationPlan insertPlan = SqlReverseGenerator.planFromSql(
                getProject(),
                "INSERT INTO users (user_name, email, status) VALUES (?, ?, ?)",
                mapperCls, "insertUserRecord", null);
        assertTrue(insertPlan.isApplicable());
        assertEquals("INSERT only modifies Java + XML (no DTO)", 2, insertPlan.changes.size());
        assertTrue(SafeChangeApplier.apply(getProject(), insertPlan).applied);
        assertTrue(mapperJava.getText(), mapperJava.getText().contains(
                "int insertUserRecord(@Param(\"userName\") String userName, @Param(\"email\") String email, @Param(\"status\") Integer status);"));
        assertTrue(mapperXml.getText(), mapperXml.getText().contains("VALUES (#{userName}, #{email}, #{status})"));

        // 3. Pure COUNT query -> returns long, no DTO/resultMap
        GenerationPlan countPlan = SqlReverseGenerator.planFromSql(
                getProject(),
                "SELECT COUNT(1) FROM users WHERE status = ?",
                mapperCls, "countActiveUsers", null);
        assertTrue(countPlan.isApplicable());
        assertEquals(2, countPlan.changes.size());
        assertTrue(SafeChangeApplier.apply(getProject(), countPlan).applied);
        assertTrue(mapperJava.getText(), mapperJava.getText().contains("long countActiveUsers(Integer status);"));
        assertTrue(mapperXml.getText(), mapperXml.getText().contains("id=\"countActiveUsers\" resultType=\"java.lang.Long\""));

        // 4. Existing XML <select> -> GenerateResultMapAndModelFromSelectIntention
        openAt(mapperXml, "id=\"findUserOrderReport\"", 4);
        IntentionAction rmIntention = myFixture.findSingleIntention(GenerateResultMapAndModelFromSelectIntention.TEXT);
        myFixture.launchAction(rmIntention);

        PsiFile reportModel = getPsiManager().findFile(
                myFixture.findFileInTempDir("demo/FindUserOrderReportResult.java"));
        assertNotNull("Model from XML <select> must be created", reportModel);
        assertTrue(reportModel.getText(), reportModel.getText().contains("private String displayName;"));
        assertTrue(reportModel.getText(), reportModel.getText().contains("private BigDecimal amount;"));
        assertTrue(reportModel.getText(), reportModel.getText().contains("private LocalDateTime createdAt;"));
        assertFalse(PsiTreeUtil.hasErrorElements(reportModel));

        XmlFile updatedXml = (XmlFile) mapperXml;
        assertTrue(updatedXml.getText(), updatedXml.getText().contains(
                "<resultMap id=\"findUserOrderReportResultMap\" type=\"demo.FindUserOrderReportResult\">"));
        assertTrue(updatedXml.getText(), updatedXml.getText().contains(
                "id=\"findUserOrderReport\" resultMap=\"findUserOrderReportResultMap\""));
        assertFalse("resultType must be replaced by resultMap",
                updatedXml.getText().contains("id=\"findUserOrderReport\" resultType="));

        // 5. Safety: <select> already having resultMap refuses intention
        openAt(mapperXml, "id=\"alreadyHasMap\"", 4);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateResultMapAndModelFromSelectIntention.TEXT));

        // 6. Safety: Refuses to overwrite existing DTO file, multiple statements, or SELECT * on unknown table
        GenerationPlan overwriteAttempt = SqlReverseGenerator.planFromSql(
                getProject(), "SELECT id, user_name FROM users", mapperCls, "selectAgain", "UsersWithOrdersDto");
        assertFalse("Must refuse overwriting existing DTO file", overwriteAttempt.isApplicable());
        assertTrue(overwriteAttempt.refusalReason, overwriteAttempt.refusalReason.contains("overwrite"));

        GenerationPlan multiStmt = SqlReverseGenerator.planFromSql(
                getProject(), "SELECT id FROM users; DELETE FROM users WHERE id = 1", mapperCls, "badMulti", null);
        assertFalse(multiStmt.isApplicable());

        GenerationPlan unknownStar = SqlReverseGenerator.planFromSql(
                getProject(), "SELECT * FROM ghost_table", mapperCls, "selectGhost", null);
        assertFalse("Must refuse SELECT * on unknown table", unknownStar.isApplicable());

        // 7. SELECT * on known DDL table expands all columns + UPDATE reverse generation infers param types
        GenerationPlan validStar = SqlReverseGenerator.planFromSql(
                getProject(), "SELECT * FROM orders WHERE user_id = :uid", mapperCls, "selectAllOrdersByUid", "OrderFullRow");
        assertTrue(validStar.isApplicable());
        assertTrue(SafeChangeApplier.apply(getProject(), validStar).applied);
        PsiFile orderRow = getPsiManager().findFile(myFixture.findFileInTempDir("demo/OrderFullRow.java"));
        assertNotNull(orderRow);
        assertTrue(orderRow.getText(), orderRow.getText().contains("private Long userId;"));
        assertTrue(orderRow.getText(), orderRow.getText().contains("private BigDecimal amount;"));
        assertTrue(mapperJava.getText(), mapperJava.getText().contains("List<OrderFullRow> selectAllOrdersByUid(Long uid);"));

        GenerationPlan updatePlan = SqlReverseGenerator.planFromSql(
                getProject(), "UPDATE users SET email = :email WHERE id = ?", mapperCls, "updateUserEmail", null);
        assertTrue(updatePlan.isApplicable());
        assertEquals(2, updatePlan.changes.size());
        assertTrue(SafeChangeApplier.apply(getProject(), updatePlan).applied);
        assertTrue(mapperJava.getText(), mapperJava.getText().contains(
                "int updateUserEmail(@Param(\"email\") String email, @Param(\"id\") Long id);"));
        assertTrue(mapperXml.getText(), mapperXml.getText().contains("SET email = #{email} WHERE id = #{id}"));
    }

    public void testGenericBaseMapperDiscoveryAndMultiOrderBy() {
        myFixture.addClass("package demo; public interface BaseMapper<T> {}");
        PsiFile customMapper = myFixture.addFileToProject("demo/CustomAccountRepo.java",
                "package demo;\n"
                        + "public interface CustomAccountRepo extends BaseMapper<User> {\n"
                        + "  void findByStatusOrderByAgeDescAndIdAsc();\n"
                        + "}\n");
        PsiFile customXml = myFixture.addFileToProject("demo/CustomAccountRepo.xml",
                "<mapper namespace=\"demo.CustomAccountRepo\">\n</mapper>\n");

        openAt(customMapper, "findByStatusOrderByAgeDescAndIdAsc", 3);
        myFixture.launchAction(myFixture.findSingleIntention(DeriveQueryFromMethodNameIntention.TEXT));
        assertTrue(customMapper.getText(),
                customMapper.getText().contains("List<User> findByStatusOrderByAgeDescAndIdAsc(Integer status);"));
        assertTrue(customXml.getText(), customXml.getText().contains("ORDER BY age DESC, id ASC"));
        assertFalse(PsiTreeUtil.hasErrorElements(customMapper));
        assertFalse(PsiTreeUtil.hasErrorElements(customXml));
    }
}
