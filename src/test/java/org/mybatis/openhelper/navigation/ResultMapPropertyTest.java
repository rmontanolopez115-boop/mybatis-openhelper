package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.psi.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;
import java.util.stream.Collectors;

public class ResultMapPropertyTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package demo; public interface OrderMapper {}");

        myFixture.addClass("package demo; public class BaseEntity<T> { private long id; private T payload; public long getId(){return id;} }");
        myFixture.addClass("package demo; public class Address { private String city; public String zip; }");
        myFixture.addClass("package demo; public class Customer { private String name; private Address address; public Address getReadOnlyAddr() { return address; } }");
        myFixture.addClass("package demo; public class Tag { private String label; }");
        myFixture.addClass("package demo; public class OrderItem { private String sku; private Tag mainTag; }");
        myFixture.addClass("package demo; import org.apache.ibatis.type.Alias; import java.util.List; "
                + "@Alias(\"orderBean\") public class Order extends BaseEntity<Customer> { "
                + "  public static String STATIC_IGNORED; "
                + "  private String orderNo; "
                + "  private Customer customer; "
                + "  private List<OrderItem> items; "
                + "  private Tag[] tags; "
                + "  private List rawItems; "
                + "  public void setExternalCode(String c) {} "
                + "  public int getReadOnlyComputed() { return 1; } "
                + "}");
        myFixture.addClass("package demo; public class VipOrder extends Order { private String vipLevel; }");
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private Set<String> complete(String fileName, String content) {
        myFixture.configureByText(fileName, content);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        return names;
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

    public void testDirectFieldsInheritedSettersGenericAndDottedProperties() {
        PsiFile xml = myFixture.addFileToProject("OrderMapper.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='orderMap' type='orderBean'>"
                        + "  <id property='id' column='id'/>"
                        + "  <result property='orderNo' column='order_no'/>"
                        + "  <result property='externalCode' column='ext_code'/>"
                        + "  <result property='customer.address.city' column='city'/>"
                        + "  <result property='customer.readOnlyAddr.zip' column='zip'/>"
                        + "  <result property='payload.name' column='payload_name'/>"
                        + "</resultMap>"
                        + "</mapper>");

        PsiElement idTarget = resolve(xml, "property='id'", 10);
        assertTrue(idTarget instanceof PsiField);
        assertEquals("id", ((PsiField) idTarget).getName());

        PsiElement orderNoTarget = resolve(xml, "property='orderNo'", 10);
        assertTrue(orderNoTarget instanceof PsiField);

        PsiElement setterTarget = resolve(xml, "property='externalCode'", 10);
        assertTrue(setterTarget instanceof PsiMethod);
        assertEquals("setExternalCode", ((PsiMethod) setterTarget).getName());

        // Dotted path segments each resolve to their own declaration
        assertEquals("customer", ((PsiField) resolve(xml, "customer.address.city", 2)).getName());
        assertEquals("address", ((PsiField) resolve(xml, "customer.address.city", 11)).getName());
        assertEquals("city", ((PsiField) resolve(xml, "customer.address.city", 18)).getName());

        // Intermediate getter-only traversal works
        assertEquals("getReadOnlyAddr", ((PsiMethod) resolve(xml, "customer.readOnlyAddr.zip", 11)).getName());
        assertEquals("zip", ((PsiField) resolve(xml, "customer.readOnlyAddr.zip", 23)).getName());

        // Generic superclass property substitution (BaseEntity<Customer>.payload -> Customer.name)
        assertEquals("payload", ((PsiField) resolve(xml, "payload.name", 2)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "payload.name", 9)).getName());

        assertEmpty(propertyWarnings(xml));

        // Completion on root and dotted paths
        Set<String> rootChoices = complete("RootComplete.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='orderBean'><result property='<caret>'/></resultMap>"
                        + "</mapper>");
        assertContainsElements(rootChoices, "id", "orderNo", "externalCode", "customer", "items", "payload");
        assertFalse(rootChoices.contains("STATIC_IGNORED"));
        assertFalse(rootChoices.contains("readOnlyComputed"));

        Set<String> dottedChoices = complete("DottedComplete.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='orderBean'><result property='customer.readOnlyAddr.<caret>'/></resultMap>"
                        + "</mapper>");
        assertContainsElements(dottedChoices, "city", "zip");

        Set<String> genericChoices = complete("GenericComplete.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='orderBean'><result property='payload.<caret>'/></resultMap>"
                        + "</mapper>");
        assertContainsElements(genericChoices, "name", "address");
    }

    public void testNestedAssociationCollectionAndDiscriminatorSupport() {
        myFixture.addFileToProject("SharedMaps.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='tagMap' type='demo.Tag'><result property='label'/></resultMap>"
                        + "</mapper>");

        PsiFile xml = myFixture.addFileToProject("Nested.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='fullOrder' type='demo.Order'>"
                        + "  <association property='customer' javaType='demo.Customer'>"
                        + "    <result property='name'/>"
                        + "    <association property='address'>"
                        + "      <result property='city'/>"
                        + "    </association>"
                        + "  </association>"
                        + "  <collection property='items' ofType='demo.OrderItem'>"
                        + "    <result property='sku'/>"
                        + "    <association property='mainTag' resultMap='tagMap'>"
                        + "      <result property='label'/>"
                        + "    </association>"
                        + "  </collection>"
                        + "  <collection property='items'>"
                        + "    <result property='sku'/>"
                        + "  </collection>"
                        + "  <collection property='tags'>"
                        + "    <result property='label'/>"
                        + "  </collection>"
                        + "  <discriminator javaType='int' column='kind'>"
                        + "    <case value='1' resultType='demo.VipOrder'>"
                        + "      <result property='vipLevel'/>"
                        + "    </case>"
                        + "  </discriminator>"
                        + "</resultMap>"
                        + "</mapper>");

        assertEquals("customer", ((PsiField) resolve(xml, "association property='customer'", 22)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "result property='name'", 17)).getName());
        assertEquals("address", ((PsiField) resolve(xml, "association property='address'", 22)).getName());
        assertEquals("city", ((PsiField) resolve(xml, "result property='city'", 17)).getName());
        assertEquals("sku", ((PsiField) resolve(xml, "result property='sku'", 17)).getName());
        assertEquals("label", ((PsiField) resolve(xml, "result property='label'", 17)).getName());
        assertEquals("vipLevel", ((PsiField) resolve(xml, "result property='vipLevel'", 17)).getName());
        assertEmpty(propertyWarnings(xml));

        // Completion inside inferred association and inferred List/Array collection
        Set<String> inferredAssoc = complete("InferredAssoc.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.Order'>"
                        + "  <association property='customer'><association property='address'><result property='<caret>'/></association></association>"
                        + "</resultMap></mapper>");
        assertContainsElements(inferredAssoc, "city", "zip");

        Set<String> inferredCollection = complete("InferredList.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.Order'>"
                        + "  <collection property='items'><result property='<caret>'/></collection>"
                        + "</resultMap></mapper>");
        assertContainsElements(inferredCollection, "sku", "mainTag");

        Set<String> inferredArray = complete("InferredArray.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.Order'>"
                        + "  <collection property='tags'><result property='<caret>'/></collection>"
                        + "</resultMap></mapper>");
        assertContainsElements(inferredArray, "label");
    }

    public void testConservativeInspectionReportsUnknownPropertiesAndAvoidsFalsePositives() {
        PsiFile bad = myFixture.addFileToProject("BadProps.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.Order'>"
                        + "  <result property='missingProp'/>"
                        + "  <result property='customer.missingNested'/>"
                        + "  <association property='customer'>"
                        + "    <result property='noSuchField'/>"
                        + "  </association>"
                        + "  <collection property='items'>"
                        + "    <result property='badItemField'/>"
                        + "  </collection>"
                        + "</resultMap>"
                        + "</mapper>");

        List<String> warnings = propertyWarnings(bad);
        assertEquals("Warnings: " + warnings, 4, warnings.size());
        assertTrue(warnings.get(0).contains("missingProp"));
        assertTrue(warnings.get(1).contains("missingNested"));
        assertTrue(warnings.get(2).contains("noSuchField"));
        assertTrue(warnings.get(3).contains("badItemField"));

        // Safe / conservative silent cases
        myFixture.addClass("package demo; public interface Projection { String getName(); }");
        myFixture.addClass("package demo; public class BrokenSub extends MissingSuper { private int a; }");
        myFixture.addClass("package demo.dup1; public class Clash {}");
        myFixture.addClass("package demo.dup2; public class Clash {}");
        myFixture.addFileToProject("mybatis-config.xml",
                "<configuration><typeAliases><package name='demo'/></typeAliases></configuration>");

        PsiFile safe = myFixture.addFileToProject("SafeSilent.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='mapType' type='map'><result property='anything'/></resultMap>"
                        + "<resultMap id='objType' type='java.lang.Object'><result property='anything'/></resultMap>"
                        + "<resultMap id='missingType' type='demo.DoesNotExist'><result property='anything'/></resultMap>"
                        + "<resultMap id='ambigType' type='Clash'><result property='anything'/></resultMap>"
                        + "<resultMap id='ifaceType' type='demo.Projection'><result property='anything'/></resultMap>"
                        + "<resultMap id='brokenSuper' type='demo.BrokenSub'><result property='anything'/></resultMap>"
                        + "<resultMap id='cycle' extends='cycle'><result property='anything'/></resultMap>"
                        + "<resultMap id='rawList' type='demo.Order'>"
                        + "  <collection property='rawItems'><result property='anything'/></collection>"
                        + "  <result property='${dynamicProp}'/>"
                        + "</resultMap>"
                        + "</mapper>");
        assertEmpty(propertyWarnings(safe));
    }

    public void testExtendsInheritsTypeAndAmbiguousNestedResultMapStaysSilent() {
        myFixture.addFileToProject("DupTagA.xml",
                "<mapper namespace='demo.OrderMapper'><resultMap id='dupTag' type='demo.Tag'/></mapper>");
        myFixture.addFileToProject("DupTagB.xml",
                "<mapper namespace='demo.OrderMapper'><resultMap id='dupTag' type='demo.Address'/></mapper>");

        PsiFile xml = myFixture.addFileToProject("ExtendsAndAmbig.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='baseOrder' type='demo.Order'/>"
                        + "<resultMap id='childOrder' extends='baseOrder'>"
                        + "  <result property='orderNo'/>"
                        + "  <result property='unknownOnChild'/>"
                        + "  <association property='customer' resultMap='dupTag'>"
                        + "    <result property='ambiguousIgnored'/>"
                        + "  </association>"
                        + "</resultMap>"
                        + "</mapper>");

        assertEquals("orderNo", ((PsiField) resolve(xml, "property='orderNo'", 10)).getName());
        assertNull(resolve(xml, "property='ambiguousIgnored'", 10));
        List<String> warnings = propertyWarnings(xml);
        assertEquals("Warnings: " + warnings, 1, warnings.size());
        assertTrue(warnings.get(0).contains("unknownOnChild"));
    }

    public void testRenamingFieldUpdatesResultMapPropertyAndDetectsOrphanedSetter() {
        PsiClass bean = myFixture.addClass("package demo; public class MutableBean { public String title; private String secret; public void setCode(String c) {} }");
        PsiFile xml = myFixture.addFileToProject("RenameProp.xml",
                "<mapper namespace='demo.OrderMapper'>"
                        + "<resultMap id='m' type='demo.MutableBean'>"
                        + "  <result property='title' column='t'/>"
                        + "  <result property='secret' column='s'/>"
                        + "  <result property='code' column='c'/>"
                        + "</resultMap>"
                        + "</mapper>");

        // Accessible field and setter renames update XML properties through PSI references.
        myFixture.renameElement(bean.findFieldByName("title", false), "headline");
        myFixture.renameElement(bean.findMethodsByName("setCode", false)[0], "setSkuCode");
        assertTrue(xml.getText(), xml.getText().contains("property='headline'"));
        assertTrue(xml.getText(), xml.getText().contains("property='skuCode'"));
        assertEmpty(propertyWarnings(xml));

        // Private field rename also updates XML resultMap properties safely via ResultPropertyRenameProcessor.
        myFixture.renameElement(bean.findFieldByName("secret", false), "hidden");
        assertTrue(xml.getText(), xml.getText().contains("property='hidden'"));
        assertEmpty(propertyWarnings(xml));
    }
}
