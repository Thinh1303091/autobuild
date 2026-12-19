package dev.autobuild;

import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class AutoBuildAddon extends MeteorAddon {
    public static final Category CATEGORY = new Category("Auto Build");

    @Override
    public void onInitialize() {
        Modules.get().add(new AutoBuild());
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "dev.autobuild";
    }
}
