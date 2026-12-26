package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.codeInsight.daemon.LineMarkerInfo;
import com.intellij.codeInsight.daemon.LineMarkerProviders;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.testing.TestParameterizedSqlIntention;

import java.awt.event.MouseEvent;

public class SqlPreviewLineMarkerProviderTest extends LightJavaCodeInsightFixtureTestCase {
    private long previews() {
        return myFixture.findAllGutters().stream().map(GutterMark::getTooltipText)
                .filter(SqlPreviewLineMarkerProvider.LABEL::equals).count();
    }

    public void testRegisteredPreviewAndNavigationCoexist() {
        myFixture.addClass("package demo; public interface Orders { int find(); }");
        myFixture.configureByText("Orders.xml", "<mapper namespace='demo.Orders'>\n"
                + "<select id='find'>SELECT 1</select>\n"
                + "<insert\n id='add'>INSERT INTO orders VALUES (1)</insert>\n"
                + "<update id='change'>UPDATE orders SET n=1</update>\n"
                + "<delete id='remove'>DELETE FROM orders</delete>\n</mapper>");
        assertEquals(4L, previews());
        assertTrue(myFixture.findAllGutters().stream().anyMatch(g ->
                "Navigate to MyBatis Mapper method".equals(g.getTooltipText())));
    }

    public void testClickUsesExactStatementWithUnsavedSqlAndCaretElsewhere() {
        myFixture.configureByText("Sample.xml", "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n<mapper namespace='demo.Missing'>\n"
                + "<select id='other'>SELECT <caret>11</select>\n"
                + "<select id='chosen'>SELECT 22 FROM orders WHERE id=#{id}</select>\n</mapper>");
        var doc = myFixture.getEditor().getDocument();
        int start = doc.getText().indexOf("22");
        WriteCommandAction.runWriteCommandAction(getProject(), () -> doc.replaceString(start, start + 2, "333"));
        PsiDocumentManager.getInstance(getProject()).commitDocument(doc);
        assertEquals(2L, previews());
        PsiElement anchor = myFixture.getFile().findElementAt(doc.getText().lastIndexOf("<select"));
        var provider = LineMarkerProviders.getInstance().allForLanguage(myFixture.getFile().getLanguage())
                .stream().filter(SqlPreviewLineMarkerProvider.class::isInstance).findFirst().orElseThrow();
        click(provider.getLineMarkerInfo(anchor));
        var result = getProject().getUserData(TestParameterizedSqlIntention.LAST_TEST_RESULT_KEY);
        assertNotNull(result);
        assertEquals("chosen", result.statementId);
        assertTrue(result.renderedSql, result.renderedSql.contains("333"));
        assertFalse(result.executedAgainstDatabase);
    }

    private <T extends PsiElement> void click(LineMarkerInfo<T> marker) {
        assertNotNull(marker);
        marker.getNavigationHandler().navigate(new MouseEvent(myFixture.getEditor().getComponent(),
                MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false), marker.getElement());
    }

    public void testNoPreviewForUnrelatedOrMalformedXml() {
        for (String xml : new String[]{
                "<root><select id='x'/></root>",
                "<mapper namespace='m' xmlns='urn:foreign'><delete id='x'/></mapper>",
                "<mapper><insert id='x'/></mapper>",
                "<mapper namespace='m'><select/><sql id='s'><update id='x'/></sql></mapper>"}) {
            myFixture.configureByText("Sample.xml", xml);
            assertEquals(xml, 0L, previews());
        }
    }

    public void testGutterSetting() {
        var settings = MyBatisSettingsState.getInstance();
        boolean original = settings.gutterIconsEnabled;
        try {
            settings.gutterIconsEnabled = false;
            myFixture.configureByText("Sample.xml", "<mapper namespace='demo.M'><select id='s'>SELECT 1</select></mapper>");
            assertEquals(0L, previews());
        } finally {
            settings.gutterIconsEnabled = original;
        }
    }
}
