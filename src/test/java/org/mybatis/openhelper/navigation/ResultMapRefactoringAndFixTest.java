package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.psi.*;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.List;
import java.util.stream.Collectors;

public class ResultMapRefactoringAndFixTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String INSERT_ACTION = GenerateResultMapPropertiesIntention.TEXT;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package lombok.experimental; public @interface Delegate {}");
        myFixture.addClass("package demo; public interface OrderMapper {}");

        myFixture.addClass("package demo; public class BaseEntity<T> { private long id; private T payload; }");
        myFixture.addClass("package demo; public class Address { private String city; public String zip; }");
        myFixture.addClass("package demo; public class Customer { "
                + "private String name; private Address address; "
                + "public Address getReadOnlyAddr() { return address; } }");
        myFixture.addClass("package demo; public class OrderItem { private String sku; }");
        myFixture.addClass("package demo; import java.util.List; "
                + "public class Order extends BaseEntity<Customer> { "
                + "  public static String IGNORED; "
                + "  private String orderNo; "
                + "  private byte[] rawBlob; "
                + "  private Customer customer; "
                + "  private List<OrderItem> items; "
                + "  private List rawList; "
                + "  public void setExternalCode(String c) {} "
                + "  public String getComputedOnly() { return orderNo; } "
                + "}");
        myFixture.addClass("package demo; public class VipOrder extends Order { private String vipLevel; }");
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    private List<String> propertyWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .filter(h -> h.getSeverity() == HighlightSeverity.WEAK_WARNING
                        && h.getDescription() != null
                        && h.getDescription().startsWith("Unknown MyBatis resultMap property"))
                .map(h -> h.getDescription())
                .collect(Collectors.toList());
    }

    public void testSafeRenamePrivateFieldFromXmlAndDottedSegmentsAcrossFiles() {
        PsiFile xml1 = myFixture.addFileToProject("OrderMapper.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='orderMap' type='demo.Order'>"
                        + "  <result property='orderNo' column='order_no'/>"
                        + "  <result property='customer.address.city' column='city'/>"
                        + "  <result property='customer.readOnlyAddr.zip' column='zip'/>"
                        + "  <association property='customer'>"
                        + "    <association property='address'>"
                        + "      <result property='city' column='c'/>"
                        + "    </association>"
                        + "  </association>"
                        + "</resultMap>"
                        + "</mapper>");
        PsiFile xml2 = myFixture.addFileToProject("OrderMapperExtra.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='extraMap' type='demo.Order'>"
                        + "  <result property='orderNo' column='no'/>"
                        + "</resultMap>"
                        + "</mapper>");

        // Rename private field directly from XML property='orderNo'
        openAt(xml1, "property='orderNo'", 11);
        myFixture.renameElementAtCaret("orderNumber");
        assertTrue(xml1.getText(), xml1.getText().contains("property='orderNumber'"));
        assertTrue(xml2.getText(), xml2.getText().contains("property='orderNumber'"));
        PsiClass orderClass = myFixture.findClass("demo.Order");
        assertNotNull(orderClass.findFieldByName("orderNumber", false));
        assertNull(orderClass.findFieldByName("orderNo", false));

        // Rename middle dotted segment 'address' from XML -> updates Java Customer.address, dotted path, and nested association
        openAt(xml1, "customer.address.city", 10);
        myFixture.renameElementAtCaret("homeAddress");
        assertTrue(xml1.getText(), xml1.getText().contains("property='customer.homeAddress.city'"));
        assertTrue(xml1.getText(), xml1.getText().contains("<association property='homeAddress'>"));
        PsiClass customerClass = myFixture.findClass("demo.Customer");
        assertNotNull(customerClass.findFieldByName("homeAddress", false));

        // Rename intermediate getter getReadOnlyAddr -> getPrimaryAddr
        PsiMethod getter = customerClass.findMethodsByName("getReadOnlyAddr", false)[0];
        myFixture.renameElement(getter, "getPrimaryAddr");
        assertTrue(xml1.getText(), xml1.getText().contains("property='customer.primaryAddr.zip'"));

        assertEmpty(propertyWarnings(xml1));
        assertEmpty(propertyWarnings(xml2));
    }

    public void testPropertyRenameDetectsDuplicateSiblingAndInvalidSetterCollisions() {
        PsiClass bean = myFixture.addClass("package demo; public class ConflictBean { "
                + "private String first; private String second; public void setCode(String c) {} }");
        PsiFile xml = myFixture.addFileToProject("Conflict.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='baseMap' type='demo.ConflictBean'>"
                        + "  <result property='first' column='f'/>"
                        + "</resultMap>"
                        + "<resultMap id='childMap' type='demo.ConflictBean' extends='baseMap'>"
                        + "  <result property='second' column='s'/>"
                        + "  <result property='code' column='c'/>"
                        + "</resultMap>"
                        + "</mapper>");

        // Renaming 'second' -> 'first' collides with both Java field and inherited resultMap property
        try {
            myFixture.renameElement(bean.findFieldByName("second", false), "first");
            fail("Expected rename collision for duplicate property 'first'");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("first"));
        }

        // Renaming setter 'setCode' -> 'updateCode' breaks MyBatis property binding
        try {
            myFixture.renameElement(bean.findMethodsByName("setCode", false)[0], "updateCode");
            fail("Expected rename collision when renaming setter to non-setter");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("breaks MyBatis resultMap property binding"));
        }
        assertTrue(xml.getText(), xml.getText().contains("property='code'"));
    }

    public void testInsertMissingPropertiesOnSelfClosingResultMapInDtdOrder() {
        PsiFile xml = myFixture.addFileToProject("InsertAll.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='orderMap' type='demo.Order'/>"
                        + "</mapper>");
        openAt(xml, "orderMap", 1);
        IntentionAction action = myFixture.findSingleIntention(INSERT_ACTION);
        myFixture.launchAction(action);

        String text = xml.getText();
        assertTrue(text, text.contains("<id property=\"id\" column=\"id\"/>"));
        assertTrue(text, text.contains("<result property=\"orderNo\" column=\"order_no\"/>"));
        assertTrue(text, text.contains("<result property=\"rawBlob\" column=\"raw_blob\"/>"));
        assertTrue(text, text.contains("<result property=\"externalCode\" column=\"external_code\"/>"));
        assertTrue(text, text.contains("<association property=\"customer\" javaType=\"demo.Customer\"/>"));
        assertTrue(text, text.contains("<association property=\"payload\" javaType=\"demo.Customer\"/>"));
        assertTrue(text, text.contains("<collection property=\"items\" ofType=\"demo.OrderItem\"/>"));
        assertTrue(text, text.contains("<collection property=\"rawList\"/>"));
        assertFalse(text, text.contains("IGNORED"));
        assertFalse(text, text.contains("computedOnly"));

        // DTD order: id < result < association < collection
        assertTrue(text.indexOf("<id ") < text.indexOf("<result "));
        assertTrue(text.lastIndexOf("<result ") < text.indexOf("<association "));
        assertTrue(text.lastIndexOf("<association ") < text.indexOf("<collection "));

        assertEmpty(propertyWarnings(xml));
        // Idempotent: once all direct properties are mapped, intention is no longer offered.
        openAt(xml, "orderMap", 1);
        assertEmpty(myFixture.filterAvailableIntentions(INSERT_ACTION));
    }

    public void testInsertMissingPropertiesRespectsExtendsDottedConstructorAndDiscriminatorOrder() {
        PsiFile xml = myFixture.addFileToProject("PartialAndExtends.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='baseOrder' type='demo.Order'>"
                        + "  <constructor><idArg name='id' column='id'/></constructor>"
                        + "  <result property='orderNo' column='order_no'/>"
                        + "  <result property='customer.name' column='cust_name'/>"
                        + "</resultMap>"
                        + "<resultMap id='vipOrder' type='demo.VipOrder' extends='baseOrder'>"
                        + "  <discriminator javaType='int' column='kind'>"
                        + "    <case value='1' resultType='demo.VipOrder'/>"
                        + "  </discriminator>"
                        + "</resultMap>"
                        + "</mapper>");

        openAt(xml, "vipOrder", 1);
        myFixture.launchAction(myFixture.findSingleIntention(INSERT_ACTION));

        String text = xml.getText();
        String vipSection = text.substring(text.indexOf("id='vipOrder'"));
        // Inherited id (constructor), orderNo, and dotted customer must NOT be duplicated in vipOrder
        assertFalse(vipSection, vipSection.contains("property=\"id\""));
        assertFalse(vipSection, vipSection.contains("property=\"orderNo\""));
        assertFalse(vipSection, vipSection.contains("property=\"customer\""));
        // Missing vipLevel and other unmapped Order fields are inserted BEFORE <discriminator>
        assertTrue(vipSection, vipSection.contains("<result property=\"vipLevel\" column=\"vip_level\"/>"));
        assertTrue(vipSection, vipSection.contains("<collection property=\"items\" ofType=\"demo.OrderItem\"/>"));
        assertTrue(vipSection.lastIndexOf("<collection ") < vipSection.indexOf("<discriminator "));
        assertEmpty(propertyWarnings(xml));

        // Nested <association> and <collection> with inferred types also support missing property insertion
        PsiFile nested = myFixture.addFileToProject("NestedFix.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.Order'>"
                        + "  <association property='customer'/>"
                        + "  <collection property='items'/>"
                        + "</resultMap>"
                        + "</mapper>");
        openAt(nested, "association property='customer'", 2);
        myFixture.launchAction(myFixture.findSingleIntention(INSERT_ACTION));
        assertTrue(nested.getText(), nested.getText().contains("<result property=\"name\" column=\"name\"/>"));
        assertTrue(nested.getText(), nested.getText().contains("<association property=\"address\" javaType=\"demo.Address\"/>"));

        openAt(nested, "collection property='items'", 2);
        myFixture.launchAction(myFixture.findSingleIntention(INSERT_ACTION));
        assertTrue(nested.getText(), nested.getText().contains("<result property=\"sku\" column=\"sku\"/>"));
        assertEmpty(propertyWarnings(nested));

        // Discriminator <case> inherits parent resultMap mappings and inserts only subtype-specific missing properties
        PsiFile disc = myFixture.addFileToProject("DiscCase.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='baseOrder' type='demo.Order'>"
                        + "  <id property='id' column='id'/>"
                        + "  <result property='orderNo' column='order_no'/>"
                        + "  <result property='rawBlob' column='raw_blob'/>"
                        + "  <result property='externalCode' column='external_code'/>"
                        + "  <association property='customer' javaType='demo.Customer'/>"
                        + "  <association property='payload' javaType='demo.Customer'/>"
                        + "  <collection property='items' ofType='demo.OrderItem'/>"
                        + "  <collection property='rawList'/>"
                        + "  <discriminator javaType='int' column='kind'>"
                        + "    <case value='1' resultType='demo.VipOrder'/>"
                        + "  </discriminator>"
                        + "</resultMap>"
                        + "</mapper>");
        openAt(disc, "case value='1'", 2);
        myFixture.launchAction(myFixture.findSingleIntention(INSERT_ACTION));
        String caseSection = disc.getText().substring(disc.getText().indexOf("<case "));
        assertTrue(caseSection, caseSection.contains("<result property=\"vipLevel\" column=\"vip_level\"/>"));
        assertFalse(caseSection, caseSection.contains("property=\"orderNo\""));
        assertFalse(caseSection, caseSection.contains("property=\"id\""));
        assertEmpty(propertyWarnings(disc));
    }

    public void testInsertMissingPropertiesRefusesUnsafeOrDelegatedContainers() {
        myFixture.addClass("package demo; public interface Projection { String getName(); }");
        myFixture.addClass("package demo; import lombok.experimental.Delegate; public class Delegated { @Delegate private Customer c; }");

        PsiFile xml = myFixture.addFileToProject("UnsafeContainers.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='mapType' type='map'/>"
                        + "<resultMap id='objType' type='java.lang.Object'/>"
                        + "<resultMap id='ifaceType' type='demo.Projection'/>"
                        + "<resultMap id='delType' type='demo.Delegated'/>"
                        + "<resultMap id='missingExt' type='demo.Order' extends='noSuchParent'/>"
                        + "<resultMap id='delegatedAssoc' type='demo.Order'>"
                        + "  <association property='customer' resultMap='mapType'/>"
                        + "</resultMap>"
                        + "</mapper>");

        for (String marker : new String[]{"mapType", "objType", "ifaceType", "delType", "missingExt", "association property='customer'"}) {
            openAt(xml, marker, 1);
            assertEmpty("Expected no intention at " + marker, myFixture.filterAvailableIntentions(INSERT_ACTION));
        }
    }
}
