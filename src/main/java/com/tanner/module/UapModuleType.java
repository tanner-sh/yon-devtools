package com.tanner.module;

import com.intellij.openapi.module.ModuleType;
import com.tanner.ui.UapIcons;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;

public class UapModuleType extends ModuleType<UapModuleBuilder> {

    public UapModuleType() {
        this("NCCMODULE");
    }

    protected UapModuleType(String id) {
        super(id);
    }

    @Override
    public @NotNull UapModuleBuilder createModuleBuilder() {
        return new UapModuleBuilder();
    }

    @Override
    public @NotNull @Nls(capitalization = Nls.Capitalization.Title) String getName() {
        return "UAP 模块";
    }

    @Override
    public @NotNull @Nls(capitalization = Nls.Capitalization.Sentence) String getDescription() {
        return "创建面向 UAP、NC6x 与 NCC 开发的业务模块";
    }

    @Override
    public @NotNull Icon getNodeIcon(boolean isOpened) {
        return UapIcons.ACTION_LOGO;
    }
}
