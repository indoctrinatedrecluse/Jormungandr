import java.io.File

plugins {
    kotlin("jvm")
    id("org.jetbrains.intellij.platform")
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion"))
        bundledPlugin("com.intellij.java")
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.JUnit5)
    }

    implementation(project(":modules:extension-core"))
    implementation(project(":modules:jupyter-integration"))
    implementation(project(":modules:database-suite"))
    implementation(project(":modules:dataframe-viewer"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

intellijPlatform {
    pluginConfiguration {
        id.set("org.jormungandr.ide")
        name.set("Jörmungandr")
        version.set(providers.gradleProperty("pluginVersion"))
        description.set("The Modular, Open-Source IDE for Python, Data Science & Analytics.")
        vendor {
            name.set("indoctrinatedrecluse")
        }
    }
}

tasks {
    runIde {
        jvmArgumentProviders.add(CommandLineArgumentProvider {
            listOf(
                "-Didea.vendor.name=indoctrinatedrecluse",
                "-Djb.consents.confirmation.enabled=false",
                "-Deua.consents.confirmation.enabled=false",
                "-Didea.initially.ask.config=false",
                "-Dide.show.tips.on.startup=false",
                "-Dide.mac.message.dialogs.as.sheets=false",
                "-Dwsl.use.remote.agent.for.nio.filesystem=false",
                "-Dwsl.enabled=false",
                "-Dide.ijent.wsldefault=false",
                "-Didea.wsl.support.enabled=false",
                "-Dide.no.platform.update=true",
                "-Didea.no.platform.update=true",
                "-Dide.check.update=false",
                "-Didea.check.updates=false",
                "-Dupdates.disabled=true"
            )
        })

        doFirst {
            val platformVer = providers.gradleProperty("platformVersion").get()
            val sandboxConfigDir = layout.buildDirectory.dir("idea-sandbox/IC-$platformVer/config").get().asFile
            val nowMs = System.currentTimeMillis()
            val acceptedStr = "rsch.send.usage.stat:1.1:0:$nowMs;eap:2021.2:0:$nowMs;\n"
            val cachedJson = """[{"consentId":"rsch.send.usage.stat","version":"1.1","text":"Help improve Jörmungandr.","printableName":"Send Usage Statistics","accepted":"false"},{"consentId":"eap","version":"2021.2","text":"Surveys","printableName":"Feedback","accepted":"false"}]"""

            // 1. Sandbox configuration paths
            listOf(
                File(sandboxConfigDir, "consentOptions"),
                File(sandboxConfigDir, "jormungandr/consentOptions"),
                File(sandboxConfigDir, "idea/consentOptions")
            ).forEach { dir ->
                dir.mkdirs()
                File(dir, "accepted").writeText(acceptedStr)
                File(dir, "cached").writeText(cachedJson)
            }

            // 2. User AppData paths for both custom vendor and JetBrains fallback
            val appData = System.getenv("APPDATA")
            if (appData != null) {
                listOf(
                    File(appData, "indoctrinatedrecluse/consentOptions"),
                    File(appData, "indoctrinatedrecluse/jormungandr/consentOptions"),
                    File(appData, "indoctrinatedrecluse/idea/consentOptions"),
                    File(appData, "JetBrains/consentOptions"),
                    File(appData, "JetBrains/jormungandr/consentOptions"),
                    File(appData, "JetBrains/idea/consentOptions")
                ).forEach { dir ->
                    try {
                        dir.mkdirs()
                        File(dir, "accepted").writeText(acceptedStr)
                        File(dir, "cached").writeText(cachedJson)
                    } catch (_: Throwable) {}
                }
            }

            val optionsDir = File(sandboxConfigDir, "options")
            optionsDir.mkdirs()

            val otherXml = File(optionsDir, "other.xml")
            if (otherXml.exists()) {
                val content = otherXml.readText()
                if (!content.contains("eua_accepted_version")) {
                    val updated = content.replace(
                        "\"keyToString\": {",
                        """"keyToString": {
    "eua_accepted_version": "2.0",
    "privacy_policy_accepted_version": "2.0",
    "previous_eua_accepted_version": "2.0",
    "ask.about.tip.of.the.day": "false",
    "show.tips.on.startup": "false",""""
                    )
                    otherXml.writeText(updated)
                }
            } else {
                otherXml.writeText(
                    """<application>
  <component name="PropertyService"><![CDATA[{
  "keyToString": {
    "eua_accepted_version": "2.0",
    "privacy_policy_accepted_version": "2.0",
    "previous_eua_accepted_version": "2.0",
    "ask.about.tip.of.the.day": "false",
    "show.tips.on.startup": "false"
  }
}]]></component>
</application>"""
                )
            }

            val generalLocalXml = File(optionsDir, "ide.general.local.xml")
            if (!generalLocalXml.exists()) {
                generalLocalXml.writeText(
                    """<application>
  <component name="GeneralLocalSettings">
    <option name="showTipsOnStartup" value="false" />
  </component>
</application>"""
                )
            }

            val lafXml = File(optionsDir, "laf.xml")
            if (!lafXml.exists() || !lafXml.readText().contains("org.jormungandr.theme")) {
                lafXml.writeText(
                    """<application>
  <component name="LafManager" autodetect="false">
    <laf themeId="org.jormungandr.theme.solarized.light" />
    <preferred-light-laf themeId="org.jormungandr.theme.solarized.light" />
    <preferred-dark-laf themeId="org.jormungandr.theme.bubblegum.barbie" />
  </component>
</application>"""
                )
            }

            val colorsSchemeXml = File(optionsDir, "colors.scheme.xml")
            if (!colorsSchemeXml.exists() || colorsSchemeXml.readText().contains("name=\"Dark\"")) {
                colorsSchemeXml.writeText(
                    """<application>
  <component name="EditorColorsManagerImpl">
    <global_color_scheme name="Solarized Light" />
  </component>
</application>"""
                )
            }

            val updatesXml = File(optionsDir, "updates.xml")
            if (!updatesXml.exists()) {
                updatesXml.writeText(
                    """<application>
  <component name="UpdatesConfigurable">
    <option name="CHECK_NEEDED" value="false" />
    <option name="PLUGINS_CHECK_NEEDED" value="false" />
    <option name="SHOW_WHATS_NEW_EDITOR" value="false" />
  </component>
</application>"""
                )
            }
        }
    }

    prepareSandbox {
        doLast {
            val pluginsDir = defaultDestinationDirectory.get().asFile
            val platformLib = File(pluginsDir, "platform-shell/lib")
            if (platformLib.exists()) {
                // 1. Move jupyter-integration plugin
                val jupyterDir = File(pluginsDir, "jupyter-integration")
                val jupyterLib = File(jupyterDir, "lib").apply { mkdirs() }
                listOf("jupyter-integration", "jeromq", "jnacl").forEach { prefix ->
                    platformLib.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { f ->
                        f.copyTo(File(jupyterLib, f.name), overwrite = true)
                        f.delete()
                    }
                }
                val jupyterMeta = File(jupyterDir, "META-INF").apply { mkdirs() }
                val jupyterSrcMeta = File(project(":modules:jupyter-integration").projectDir, "src/main/resources/META-INF")
                jupyterSrcMeta.listFiles()?.filter { it.name.startsWith("pluginIcon") }?.forEach { f ->
                    f.copyTo(File(jupyterMeta, f.name), overwrite = true)
                }

                // 2. Move dataframe-viewer plugin
                val dfDir = File(pluginsDir, "dataframe-viewer")
                val dfLib = File(dfDir, "lib").apply { mkdirs() }
                listOf("dataframe-viewer", "duckdb_jdbc").forEach { prefix ->
                    platformLib.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { f ->
                        f.copyTo(File(dfLib, f.name), overwrite = true)
                        f.delete()
                    }
                }
                val dfMeta = File(dfDir, "META-INF").apply { mkdirs() }
                val dfSrcMeta = File(project(":modules:dataframe-viewer").projectDir, "src/main/resources/META-INF")
                dfSrcMeta.listFiles()?.filter { it.name.startsWith("pluginIcon") }?.forEach { f ->
                    f.copyTo(File(dfMeta, f.name), overwrite = true)
                }

                // 3. Move database-suite plugin
                val dbDir = File(pluginsDir, "database-suite")
                val dbLib = File(dbDir, "lib").apply { mkdirs() }
                listOf("database-suite", "sqlite-jdbc", "mongodb-driver", "bson", "kafka-clients", "lz4-java", "snappy-java", "zstd-jni").forEach { prefix ->
                    platformLib.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { f ->
                        f.copyTo(File(dbLib, f.name), overwrite = true)
                        f.delete()
                    }
                }
                val dbMeta = File(dbDir, "META-INF").apply { mkdirs() }
                val dbSrcMeta = File(project(":modules:database-suite").projectDir, "src/main/resources/META-INF")
                dbSrcMeta.listFiles()?.filter { it.name.startsWith("pluginIcon") }?.forEach { f ->
                    f.copyTo(File(dbMeta, f.name), overwrite = true)
                }

                // 4. Copy platform-shell plugin icons
                val shellMeta = File(File(pluginsDir, "platform-shell"), "META-INF").apply { mkdirs() }
                val shellSrcMeta = File(projectDir, "src/main/resources/META-INF")
                shellSrcMeta.listFiles()?.filter { it.name.startsWith("pluginIcon") }?.forEach { f ->
                    f.copyTo(File(shellMeta, f.name), overwrite = true)
                }
            }
        }
    }
}
