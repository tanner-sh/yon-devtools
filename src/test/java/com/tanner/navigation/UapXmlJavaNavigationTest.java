package com.tanner.navigation;

import com.intellij.codeInsight.daemon.LineMarkerInfo;
import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlToken;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.util.ArrayList;
import java.util.List;

public class UapXmlJavaNavigationTest extends BasePlatformTestCase {

    public void testUpmAndActionXmlResolveJavaClassReferencesAndProvideGutterMarkers() {
        PsiClass itfClass = addJavaClass(
                "nc/itf/demo/IDemoMaintain.java",
                "package nc.itf.demo; public interface IDemoMaintain {}"
        );
        PsiClass implClass = addJavaClass(
                "nc/impl/demo/DemoMaintainImpl.java",
                "package nc.impl.demo; public class DemoMaintainImpl implements nc.itf.demo.IDemoMaintain {}"
        );
        PsiClass actionClass = addJavaClass(
                "nccloud/web/demo/SaveDemoAction.java",
                "package nccloud.web.demo; public class SaveDemoAction {}"
        );

        // 1. Verify .upm is recognized as XML and <interface> & <implementation> resolve to PsiClass
        PsiFile upmFile = myFixture.addFileToProject(
                "META-INF/demo.upm",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <module name="demo">
                    <public>
                        <component>
                            <interface>nc.itf.demo.IDemoMaintain</interface>
                            <implementation>nc.impl.demo.DemoMaintainImpl</implementation>
                        </component>
                    </public>
                </module>
                """
        );
        assertEquals(XmlFileType.INSTANCE, upmFile.getFileType());

        int itfOffset = upmFile.getText().indexOf("IDemoMaintain");
        PsiReference upmRef = upmFile.findReferenceAt(itfOffset);
        assertNotNull(upmRef);
        assertEquals(itfClass, upmRef.resolve());

        int implOffset = upmFile.getText().indexOf("DemoMaintainImpl");
        PsiReference implRef = upmFile.findReferenceAt(implOffset);
        assertNotNull(implRef);
        assertEquals(implClass, implRef.resolve());

        UapConfigSyncLineMarkerProvider markerProvider = new UapConfigSyncLineMarkerProvider();
        List<LineMarkerInfo<?>> upmMarkers = collectMarkers(upmFile, markerProvider);
        assertEquals(1, upmMarkers.size());

        // 2. Verify NCC Action XML <clazz> resolves to SaveDemoAction and provides sync gutter marker
        PsiFile actionXml = myFixture.addFileToProject(
                "src/client/yyconfig/modules/demo/action/demo_action.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <actions>
                    <action>
                        <name>demo.save</name>
                        <label>保存</label>
                        <clazz>nccloud.web.demo.SaveDemoAction</clazz>
                    </action>
                </actions>
                """
        );
        int actionOffset = actionXml.getText().indexOf("SaveDemoAction");
        PsiReference actionRef = actionXml.findReferenceAt(actionOffset);
        assertNotNull(actionRef);
        assertEquals(actionClass, actionRef.resolve());

        List<LineMarkerInfo<?>> actionMarkers = collectMarkers(actionXml, markerProvider);
        assertEquals(1, actionMarkers.size());
    }

    private PsiClass addJavaClass(String relativePath, String code) {
        PsiJavaFile javaFile = (PsiJavaFile) myFixture.addFileToProject(relativePath, code);
        return javaFile.getClasses()[0];
    }

    private static List<LineMarkerInfo<?>> collectMarkers(
            PsiFile file,
            UapConfigSyncLineMarkerProvider provider
    ) {
        List<LineMarkerInfo<?>> markers = new ArrayList<>();
        for (XmlToken token : PsiTreeUtil.findChildrenOfType(file, XmlToken.class)) {
            LineMarkerInfo<?> info = provider.getLineMarkerInfo(token);
            if (info != null) {
                markers.add(info);
            }
        }
        return markers;
    }
}
