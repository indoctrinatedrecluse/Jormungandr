package org.jormungandr.shell.branding

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.diagnostic.Logger
import org.jormungandr.shell.icon.JormungandrIcons
import org.jormungandr.shell.ui.about.AboutAction
import java.awt.*
import java.awt.event.AWTEventListener
import java.awt.event.WindowEvent
import java.lang.reflect.Field
import java.lang.reflect.Proxy
import javax.swing.*

/**
 * Universal Branding & White-Labeling Engine for Jörmungandr IDE.
 *
 * Replaces upstream IntelliJ IDEA and JetBrains branding throughout the application:
 * 1. Mutates ApplicationNamesInfo (product name, full name, edition, script, motto).
 * 2. Mutates ApplicationInfoImpl (company name, company URL, copyright, logos, doc URLs).
 * 3. Intercepts and shields ConsentOptions against NPE on white-labeled vendor configurations.
 * 4. Enforces Jörmungandr multi-resolution window icons on title bars and taskbars.
 * 5. Intercepts and transforms window titles and UI labels across all frames, dialogs, and menus.
 * 6. Replaces upstream About action with Jörmungandr About action.
 * 7. Rebrands ActionManager action template presentations and descriptions.
 */
object JormungandrBranding {

    private val LOG = Logger.getInstance(JormungandrBranding::class.java)

    const val PRODUCT_NAME = "Jörmungandr"
    const val VENDOR_NAME = "indoctrinatedrecluse"
    const val COMPANY_NAME = "Indoctrinated Recluse"
    const val COMPANY_URL = "https://github.com/indoctrinatedrecluse/Jormungandr"
    const val MOTTO = "The Modular IDE for Data Science & Analytics"

    private val REPLACEMENT_MAP = listOf(
        "Welcome to IntelliJ IDEA Community Edition" to "Welcome to $PRODUCT_NAME",
        "Welcome to IntelliJ IDEA Ultimate Edition" to "Welcome to $PRODUCT_NAME",
        "Welcome to IntelliJ IDEA Ultimate" to "Welcome to $PRODUCT_NAME",
        "Welcome to IntelliJ IDEA" to "Welcome to $PRODUCT_NAME",
        "Welcome to IntelliJ" to "Welcome to $PRODUCT_NAME",
        "IntelliJ IDEA Community Edition" to PRODUCT_NAME,
        "IntelliJ IDEA Ultimate Edition" to PRODUCT_NAME,
        "IntelliJ IDEA Ultimate" to PRODUCT_NAME,
        "IntelliJ IDEA" to PRODUCT_NAME,
        "IntelliJ Platform" to "$PRODUCT_NAME Core Platform",
        "IntelliJ" to PRODUCT_NAME,
        "JetBrains s.r.o." to COMPANY_NAME,
        "JetBrains Community" to "$PRODUCT_NAME Community",
        "JetBrains Account" to "$PRODUCT_NAME Account",
        "JetBrains Marketplace" to "$PRODUCT_NAME Plugin Registry",
        "JetBrains Privacy Policy" to "$PRODUCT_NAME Privacy Policy",
        "JetBrains" to PRODUCT_NAME,
        "IDEA" to PRODUCT_NAME
    )

    @Volatile
    private var isInitialized = false

    @Volatile
    private var awtEventListener: AWTEventListener? = null

    /**
     * Initializes the complete branding overhaul across the application runtime.
     */
    fun initialize() {
        if (isInitialized) return
        isInitialized = true

        LOG.info("Initializing Jörmungandr comprehensive white-label branding overhaul...")

        patchApplicationNamesInfo()
        patchApplicationInfo()
        patchConsentOptions()
        replaceUpstreamAboutAction()
        registerUpdateActions()
        suppressUpstreamJetBrainsUpdates()
        rebrandActionManager()
        installGlobalWindowInterceptor()
        rebrandAllWindows()

        LOG.info("Jörmungandr branding overhaul successfully initialized.")
    }

    /**
     * Reflectively modifies ApplicationNamesInfo instance to report Jörmungandr identity.
     */
    fun patchApplicationNamesInfo() {
        try {
            val namesClass = Class.forName("com.intellij.openapi.application.ApplicationNamesInfo")
            val instanceMethod = namesClass.getMethod("getInstance")
            val instance = instanceMethod.invoke(null) ?: return

            setFieldValue(namesClass, instance, "myProductName", PRODUCT_NAME)
            setFieldValue(namesClass, instance, "myFullProductName", PRODUCT_NAME)
            setFieldValue(namesClass, instance, "myEditionName", null)
            setFieldValue(namesClass, instance, "myScriptName", "jormungandr")
            setFieldValue(namesClass, instance, "myMotto", MOTTO)

            LOG.info("Successfully patched ApplicationNamesInfo to '$PRODUCT_NAME'.")
        } catch (e: Throwable) {
            LOG.warn("Could not patch ApplicationNamesInfo", e)
        }
    }

    /**
     * Reflectively modifies ApplicationInfoImpl instance to report Indoctrinated Recluse attribution,
     * logos, URLs, and copyright dates.
     */
    fun patchApplicationInfo() {
        val targets = mutableListOf<Any>()
        try {
            val appInfoClass = Class.forName("com.intellij.openapi.application.impl.ApplicationInfoImpl")
            val getShadow = appInfoClass.getMethod("getShadowInstance")
            val shadowInstance = getShadow.invoke(null)
            if (shadowInstance != null) {
                targets.add(shadowInstance)
            }
        } catch (e: Throwable) {
            LOG.warn("Could not get ApplicationInfoImpl.getShadowInstance()", e)
        }

        try {
            val appClass = Class.forName("com.intellij.openapi.application.ApplicationManager")
            val getApp = appClass.getMethod("getApplication")
            val app = getApp.invoke(null)
            if (app != null) {
                val appInfoInterface = Class.forName("com.intellij.openapi.application.ApplicationInfo")
                val getService = app.javaClass.getMethod("getService", Class::class.java)
                val serviceInstance = getService.invoke(app, appInfoInterface)
                if (serviceInstance != null && !targets.contains(serviceInstance)) {
                    targets.add(serviceInstance)
                }
            }
        } catch (_: Throwable) {
            // Application not initialized yet or running outside full container
        }

        try {
            val appInfoExClass = Class.forName("com.intellij.openapi.application.ex.ApplicationInfoEx")
            val getInstanceEx = appInfoExClass.getMethod("getInstanceEx")
            val instanceEx = getInstanceEx.invoke(null)
            if (instanceEx != null && !targets.contains(instanceEx)) {
                targets.add(instanceEx)
            }
        } catch (_: Throwable) {
            // ApplicationInfoEx not initialized yet
        }

        for (target in targets) {
            try {
                val targetClass = target.javaClass
                setFieldValue(targetClass, target, "myCompanyName", COMPANY_NAME)
                setFieldValue(targetClass, target, "myShortCompanyName", COMPANY_NAME)
                setFieldValue(targetClass, target, "myCompanyUrl", COMPANY_URL)
                setFieldValue(targetClass, target, "myCopyrightStart", "2025")
                setFieldValue(targetClass, target, "splashImageUrl", "/splash/splash.png")
                setFieldValue(targetClass, target, "eapSplashImageUrl", "/splash/splash.png")
                setFieldValue(targetClass, target, "svgIconUrl", "/icons/jormungandr.svg")
                setFieldValue(targetClass, target, "mySvgEapIconUrl", "/icons/jormungandr.svg")
                setFieldValue(targetClass, target, "mySmallSvgIconUrl", "/icons/jormungandr_16.svg")
                setFieldValue(targetClass, target, "mySmallSvgEapIconUrl", "/icons/jormungandr_16.svg")
                setFieldValue(targetClass, target, "myWelcomeScreenLogoUrl", "/icons/jormungandr_64.png")
                setFieldValue(targetClass, target, "myProductUrl", COMPANY_URL)
                setFieldValue(targetClass, target, "myDocumentationUrl", "$COMPANY_URL#readme")
                setFieldValue(targetClass, target, "mySupportUrl", "$COMPANY_URL/issues")
                setFieldValue(targetClass, target, "myFeedbackUrl", "$COMPANY_URL/issues")
                setFieldValue(targetClass, target, "myYoutrackUrl", "$COMPANY_URL/issues")
                LOG.info("Successfully patched ApplicationInfo instance (${targetClass.name}) to '$COMPANY_NAME'.")
            } catch (e: Throwable) {
                LOG.warn("Could not patch ApplicationInfo target ${target.javaClass.name}", e)
            }
        }
    }

    /**
     * Reflectively guards and intercepts ConsentOptions to guarantee that GDPR and usage statistics
     * consent queries never throw NullPointerException on custom/white-labeled vendor builds.
     */
    fun patchConsentOptions() {
        try {
            val consentOptionsClass = Class.forName("com.intellij.ide.gdpr.ConsentOptions")
            val getInstanceMethod = consentOptionsClass.getMethod("getInstance")
            val instance = getInstanceMethod.invoke(null) ?: return

            val backendField = consentOptionsClass.getDeclaredField("myBackend").apply { isAccessible = true }
            val originalBackend = backendField.get(instance)

            val backendInterface = Class.forName("com.intellij.ide.gdpr.ConsentOptions\$IOBackend")
            val fallbackJson = """[{"consentId":"rsch.send.usage.stat","version":"1.1","text":"Help improve Jörmungandr by sending anonymous usage statistics and diagnostics.","printableName":"Send Usage Statistics","accepted":"false"},{"consentId":"eap","version":"2021.2","text":"Send feedback requests and survey participation.","printableName":"Send feedback requests and surveys","accepted":"false"}]"""
            val fallbackConfirmed = "rsch.send.usage.stat:1.1:0:${System.currentTimeMillis()};eap:2021.2:0:${System.currentTimeMillis()};"

            val proxyBackend = Proxy.newProxyInstance(
                backendInterface.classLoader,
                arrayOf(backendInterface)
            ) { _, method, args ->
                when (method.name) {
                    "readBundledConsents", "readDefaultConsents" -> {
                        val res = try {
                            if (originalBackend != null) method.invoke(originalBackend, *(args ?: emptyArray())) as? String else null
                        } catch (_: Throwable) { null }
                        if (res.isNullOrBlank()) fallbackJson else res
                    }
                    "readConfirmedConsents" -> {
                        val res = try {
                            if (originalBackend != null) method.invoke(originalBackend, *(args ?: emptyArray())) as? String else null
                        } catch (_: Throwable) { null }
                        if (res.isNullOrBlank()) fallbackConfirmed else res
                    }
                    else -> {
                        if (originalBackend != null) {
                            try {
                                method.invoke(originalBackend, *(args ?: emptyArray()))
                            } catch (_: Throwable) { null }
                        } else null
                    }
                }
            }

            backendField.set(instance, proxyBackend)
            LOG.info("Successfully patched ConsentOptions IOBackend with resilient fallback provider.")
        } catch (e: Throwable) {
            LOG.warn("Could not patch ConsentOptions IOBackend (non-fatal)", e)
        }
    }

    /**
     * Inspects all registered actions in ActionManager and replaces IntelliJ/JetBrains
     * substrings in their template text and description.
     */
    fun rebrandActionManager() {
        try {
            val actionManager = ActionManager.getInstance() ?: return
            val actionIds = actionManager.getActionIdList("")
            for (id in actionIds) {
                val action = actionManager.getAction(id) ?: continue
                val text = action.templatePresentation.text
                if (text != null) {
                    val rebranded = rebrandText(text)
                    if (rebranded != text) {
                        action.templatePresentation.setText(rebranded)
                    }
                }
                val desc = action.templatePresentation.description
                if (desc != null) {
                    val rebranded = rebrandText(desc)
                    if (rebranded != desc) {
                        action.templatePresentation.description = rebranded
                    }
                }
            }
            LOG.info("Successfully rebranded ActionManager action presentations (${actionIds.size} inspected).")
        } catch (e: Throwable) {
            LOG.warn("Could not rebrand ActionManager actions (non-fatal)", e)
        }
    }

    /**
     * Replaces upstream IntelliJ 'About' action with Jörmungandr's custom AboutAction in ActionManager.
     */
    fun replaceUpstreamAboutAction() {
        try {
            val actionManager = ActionManager.getInstance() ?: return
            val aboutAction = AboutAction()
            val existing = actionManager.getAction("About")
            if (existing != null && existing !is AboutAction) {
                actionManager.replaceAction("About", aboutAction)
                LOG.info("Replaced upstream 'About' action with Jörmungandr AboutAction.")
            }
        } catch (e: Throwable) {
            LOG.warn("Could not replace upstream About action (non-fatal)", e)
        }
    }

    /**
     * Registers Jörmungandr CheckForUpdatesAction and replaces upstream CheckForUpdate.
     */
    fun registerUpdateActions() {
        try {
            val actionManager = ActionManager.getInstance() ?: return
            val updateAction = org.jormungandr.shell.update.CheckForUpdatesAction()
            val existing = actionManager.getAction("CheckForUpdate")
            if (existing != null && existing !is org.jormungandr.shell.update.CheckForUpdatesAction) {
                actionManager.replaceAction("CheckForUpdate", updateAction)
            } else if (actionManager.getAction("JormungandrCheckForUpdates") == null) {
                actionManager.registerAction("JormungandrCheckForUpdates", updateAction)
            }

            // Remove duplicate upstream 'CheckForUpdate' from HelpMenu if Jormungandr.CheckForUpdates is present
            val helpGroup = actionManager.getAction("HelpMenu")
            if (helpGroup is com.intellij.openapi.actionSystem.DefaultActionGroup) {
                val children = helpGroup.getChildren(null)
                val hasJormungandrItem = children.any { child ->
                    val id = actionManager.getId(child)
                    id == "Jormungandr.CheckForUpdates" || id == "JormungandrCheckForUpdates"
                }
                if (hasJormungandrItem) {
                    for (child in children) {
                        val id = actionManager.getId(child)
                        if (id == "CheckForUpdate") {
                            helpGroup.remove(child)
                            LOG.info("Removed duplicate upstream 'CheckForUpdate' from HelpMenu.")
                        }
                    }
                }
            }
            LOG.info("Registered Jörmungandr CheckForUpdatesAction.")
        } catch (e: Throwable) {
            LOG.warn("Could not register CheckForUpdates action (non-fatal)", e)
        }
    }

    /**
     * Suppresses upstream JetBrains automatic update checks, background polling,
     * and update notifications so users only receive Jörmungandr updates.
     */
    fun suppressUpstreamJetBrainsUpdates() {
        try {
            // 1. Force runtime System properties to disable JetBrains platform update checking
            val updateProps = listOf(
                "ide.no.platform.update" to "true",
                "idea.no.platform.update" to "true",
                "ide.check.update" to "false",
                "idea.check.updates" to "false",
                "updates.disabled" to "true",
                "idea.external.update.manager" to "disabled"
            )
            for ((key, value) in updateProps) {
                try {
                    System.setProperty(key, value)
                } catch (_: Throwable) {}
            }

            // 2. Disable update checks in UpdateSettings
            val updateSettingsClass = Class.forName("com.intellij.openapi.updateSettings.impl.UpdateSettings")
            val getInstance = updateSettingsClass.getMethod("getInstance")
            val updateSettings = getInstance.invoke(null)
            if (updateSettings != null) {
                try {
                    val setCheckNeeded = updateSettingsClass.getMethod("setCheckNeeded", Boolean::class.javaPrimitiveType)
                    setCheckNeeded.invoke(updateSettings, false)
                } catch (_: Throwable) {}
                try {
                    val setPluginsCheckNeeded = updateSettingsClass.getMethod("setPluginsCheckNeeded", Boolean::class.javaPrimitiveType)
                    setPluginsCheckNeeded.invoke(updateSettings, false)
                } catch (_: Throwable) {}
                try {
                    val setPluginsAutoUpdateEnabled = updateSettingsClass.getMethod("setPluginsAutoUpdateEnabled", Boolean::class.javaPrimitiveType)
                    setPluginsAutoUpdateEnabled.invoke(updateSettings, false)
                } catch (_: Throwable) {}
                try {
                    val setShowWhatsNewEditor = updateSettingsClass.getMethod("setShowWhatsNewEditor", Boolean::class.javaPrimitiveType)
                    setShowWhatsNewEditor.invoke(updateSettings, false)
                } catch (_: Throwable) {}

                // Also update persistent state
                try {
                    val getState = updateSettingsClass.getMethod("getState")
                    val state = getState.invoke(updateSettings)
                    if (state != null) {
                        try {
                            val stateCheck = state.javaClass.getMethod("setCheckNeeded", Boolean::class.javaPrimitiveType)
                            stateCheck.invoke(state, false)
                        } catch (_: Throwable) {}
                        try {
                            val statePlugins = state.javaClass.getMethod("setPluginsCheckNeeded", Boolean::class.javaPrimitiveType)
                            statePlugins.invoke(state, false)
                        } catch (_: Throwable) {}
                        try {
                            val stateWhatsNew = state.javaClass.getMethod("setShowWhatsNewEditor", Boolean::class.javaPrimitiveType)
                            stateWhatsNew.invoke(state, false)
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }

            // 3. Cancel any scheduled background update checks in UpdateCheckerService
            try {
                val updateServiceClass = Class.forName("com.intellij.openapi.updateSettings.impl.UpdateCheckerService")
                val getServiceInstance = updateServiceClass.getMethod("getInstance")
                val updateService = getServiceInstance.invoke(null)
                if (updateService != null) {
                    val cancelChecks = updateServiceClass.getMethod("cancelChecks")
                    cancelChecks.invoke(updateService)
                }
            } catch (_: Throwable) {}

            // 4. Mute upstream NotificationGroups for IDE and Plugin Updates
            try {
                val notifConfigClass = Class.forName("com.intellij.notification.impl.NotificationsConfigurationImpl")
                val getNotifConfig = notifConfigClass.getMethod("getInstanceImpl")
                val notifConfig = getNotifConfig.invoke(null)
                if (notifConfig != null) {
                    val noneType = Class.forName("com.intellij.notification.NotificationDisplayType").getField("NONE").get(null)
                    val changeSettingsMethod = notifConfigClass.getMethod(
                        "changeSettings",
                        String::class.java,
                        Class.forName("com.intellij.notification.NotificationDisplayType"),
                        Boolean::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                    val groupsToMute = listOf(
                        "IDE and Plugin Updates",
                        "Platform Updates",
                        "Updates",
                        "Plugins Updates",
                        "Plugin Update",
                        "Plugin updates",
                        "System Updates",
                        "ide.updates",
                        "Plugin Manager Updates",
                        "External System Updates"
                    )
                    for (groupId in groupsToMute) {
                        try {
                            changeSettingsMethod.invoke(notifConfig, groupId, noneType, false, false)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}

            LOG.info("Successfully suppressed upstream JetBrains update checks and notifications.")
        } catch (e: Throwable) {
            LOG.warn("Could not suppress upstream JetBrains updates (non-fatal)", e)
        }
    }

    /**
     * Installs a permanent AWT Event Listener that brands any existing or newly spawned
     * Window, Frame, Dialog, or popup component.
     */
    fun installGlobalWindowInterceptor() {
        if (GraphicsEnvironment.isHeadless()) return
        if (awtEventListener != null) return

        val listener = AWTEventListener { event ->
            if (event is WindowEvent && (event.id == WindowEvent.WINDOW_OPENED || event.id == WindowEvent.WINDOW_ACTIVATED)) {
                event.window?.let { win ->
                    brandWindow(win)
                }
            }
        }
        awtEventListener = listener
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.WINDOW_EVENT_MASK)
        LOG.info("Registered global AWT window branding interceptor.")
    }

    /**
     * Set of monitored containers to ensure ContainerListener is attached at most once per container.
     */
    private val monitoredContainers = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Container, Boolean>())

    /**
     * Recursively attaches container listeners so any lazily added components
     * (e.g. TabbedWelcomeScreen cards, EmptyStateProjectsPanel, dynamically loaded toolbars)
     * are automatically rebranded immediately when attached to the hierarchy.
     */
    private fun attachDynamicRebrandingListener(container: Container) {
        if (!monitoredContainers.add(container)) return

        container.addContainerListener(object : java.awt.event.ContainerListener {
            override fun componentAdded(e: java.awt.event.ContainerEvent) {
                val child = e.child
                if (child is Container) {
                    attachDynamicRebrandingListener(child)
                    rebrandComponents(child)
                } else if (child != null) {
                    rebrandSingleComponent(child)
                }
            }

            override fun componentRemoved(e: java.awt.event.ContainerEvent) {}
        })

        for (comp in container.components) {
            if (comp is Container) {
                attachDynamicRebrandingListener(comp)
            }
        }
    }

    /**
     * Brands a specific Window instance (title bar icon, title text, and child UI elements).
     */
    fun brandWindow(win: Window) {
        val className = win.javaClass.name
        if (className.contains("Progress") || className.contains("Modal") || className.contains("Saving")) {
            return
        }
        if (com.intellij.openapi.application.ApplicationManager.getApplication()?.isDisposed == true) {
            return
        }
        val isWelcomeFrame = className.contains("Welcome") ||
                (win.javaClass.interfaces.any { it.name.contains("IdeFrame") } &&
                 runCatching { win.javaClass.getMethod("getProject").invoke(win) == null }.getOrDefault(false))

        SwingUtilities.invokeLater {
            try {
                if (com.intellij.openapi.application.ApplicationManager.getApplication()?.isDisposed == true) {
                    return@invokeLater
                }
                // 1. Enforce Jörmungandr multi-resolution window icon on title bar and taskbar
                val icons = JormungandrIcons.getIconImages()
                if (icons.isNotEmpty()) {
                    win.iconImages = icons
                }

                // 2. Rebrand title and decorate with license badge
                if (win is Frame) {
                    val currentTitle = win.title
                    if (currentTitle != null) {
                        var rebranded = if (isWelcomeFrame) {
                            "Welcome to $PRODUCT_NAME"
                        } else {
                            rebrandText(currentTitle)
                        }
                        val license = runCatching { org.jormungandr.core.license.LicenseService.getInstance().currentLicense.value }.getOrNull()
                        val tag = when (license?.licenseType) {
                            org.jormungandr.core.license.LicenseType.ADMIN -> " [ADMIN PRIVILEGED]"
                            org.jormungandr.core.license.LicenseType.DEVELOPER -> " [DEV EDITION]"
                            org.jormungandr.core.license.LicenseType.USER -> " [USER LICENSE]"
                            org.jormungandr.core.license.LicenseType.TRIAL -> " [TRIAL (${license.trialDaysRemaining}d)]"
                            null -> ""
                        }
                        if (!rebranded.contains("ADMIN") && !rebranded.contains("DEV") && !rebranded.contains("USER") && !rebranded.contains("TRIAL")) {
                            rebranded += tag
                        }
                        if (rebranded != currentTitle) {
                            win.title = rebranded
                        }
                    }
                } else if (win is Dialog) {
                    val currentTitle = win.title
                    if (currentTitle != null) {
                        val rebranded = rebrandText(currentTitle)
                        if (rebranded != currentTitle) {
                            win.title = rebranded
                        }
                    }
                }

                // 3. Attach dynamic container listener to capture lazily loaded cards and empty panels
                attachDynamicRebrandingListener(win)

                // 4. Rebrand child components
                rebrandComponents(win)

                // 5. If this is a Welcome Frame, schedule delayed rebrand sweeps to catch async card transitions
                if (isWelcomeFrame) {
                    val delays = intArrayOf(150, 400, 1000, 2500)
                    for (delay in delays) {
                        val timer = Timer(delay) {
                            if (win.isDisplayable) {
                                rebrandComponents(win)
                            }
                        }
                        timer.isRepeats = false
                        timer.start()
                    }
                }
            } catch (e: Throwable) {
                LOG.warn("Could not brand window: ${win.javaClass.name}", e)
            }
        }
    }

    /**
     * Immediately applies branding to all existing Frames and Windows.
     */
    fun rebrandAllWindows() {
        if (GraphicsEnvironment.isHeadless()) return
        SwingUtilities.invokeLater {
            try {
                for (frame in Frame.getFrames()) {
                    brandWindow(frame)
                }
                for (window in Window.getWindows()) {
                    brandWindow(window)
                }
            } catch (e: Throwable) {
                LOG.warn("Could not rebrand all existing windows", e)
            }
        }
    }

    /**
     * Inspects and rebrands an individual UI component (label, text pane, button, tooltip).
     */
    fun rebrandSingleComponent(comp: Component) {
        when (comp) {
            is JLabel -> {
                val text = comp.text
                if (text != null && text.isNotEmpty()) {
                    val rebranded = rebrandText(text)
                    if (rebranded != text) {
                        comp.text = rebranded
                    }
                }
                val compClass = comp.javaClass.name
                val accessibleName = comp.accessibleContext?.accessibleName
                val isWelcomeLogo = compClass.contains("WelcomeScreenComponentFactory") ||
                        compClass.contains("createSmallLogo") ||
                        compClass.contains("createLogo") ||
                        accessibleName == "Application icon" ||
                        compClass.contains("CustomHeader") ||
                        compClass.contains("createProductIcon") ||
                        comp.name == "productIcon" ||
                        comp.name == "welcomeLogo"

                val currentIcon = comp.icon
                val isIdeaIcon = currentIcon != null && (
                        currentIcon.toString().contains("idea", ignoreCase = true) ||
                        currentIcon.toString().contains("intellij", ignoreCase = true)
                )

                if (isWelcomeLogo || isIdeaIcon) {
                    val h = if (currentIcon != null && currentIcon.iconHeight > 0) currentIcon.iconHeight else comp.height
                    val replacementIcon = when {
                        h > 40 -> JormungandrIcons.LOGO_64
                        h > 20 -> JormungandrIcons.LOGO_32
                        else -> JormungandrIcons.APP_ICON
                    }
                    if (comp.icon !== replacementIcon) {
                        comp.icon = replacementIcon
                        comp.revalidate()
                        comp.repaint()
                    }
                }
            }
            is javax.swing.text.JTextComponent -> {
                val text = comp.text
                if (text != null && (text.contains("IntelliJ") || text.contains("IDEA") || text.contains("JetBrains"))) {
                    comp.text = rebrandText(text)
                }
            }
            is AbstractButton -> {
                val text = comp.text
                if (text != null && text.isNotEmpty()) {
                    val rebranded = rebrandText(text)
                    if (rebranded != text) {
                        comp.text = rebranded
                    }
                }
            }
            is JTabbedPane -> {
                for (i in 0 until comp.tabCount) {
                    val title = comp.getTitleAt(i)
                    if (title != null) {
                        val rebranded = rebrandText(title)
                        if (rebranded != title) {
                            comp.setTitleAt(i, rebranded)
                        }
                    }
                }
            }
            is JToolTip -> {
                val tip = comp.tipText
                if (tip != null && tip.isNotEmpty()) {
                    val rebranded = rebrandText(tip)
                    if (rebranded != tip) {
                        comp.tipText = rebranded
                    }
                }
            }
        }
        if (comp is JComponent) {
            val tip = comp.toolTipText
            if (tip != null && (tip.contains("IntelliJ") || tip.contains("IDEA") || tip.contains("JetBrains"))) {
                comp.toolTipText = rebrandText(tip)
            }
        }
    }

    /**
     * Recursively traverses a component container to substitute upstream branding substrings and logos.
     */
    fun rebrandComponents(container: Container) {
        // Inspect for CustomHeader
        if (container.javaClass.name.contains("CustomHeader")) {
            patchCustomHeader(container)
        }

        rebrandSingleComponent(container)

        for (comp in container.components) {
            rebrandSingleComponent(comp)
            if (comp is Container && comp.componentCount > 0) {
                rebrandComponents(comp)
            }
        }
    }

    /**
     * Reflectively updates the iconProvider of IntelliJ's CustomHeader
     * to provide the Jörmungandr World Serpent icon.
     */
    private fun patchCustomHeader(customHeader: Container) {
        try {
            val field = customHeader.javaClass.getDeclaredField("iconProvider").apply { isAccessible = true }
            val scaleContextCacheClass = Class.forName("com.intellij.ui.scale.ScaleContextCache")
            val constructor = scaleContextCacheClass.getConstructor(kotlin.jvm.functions.Function1::class.java)
            val lambda: (Any?) -> Icon = { JormungandrIcons.APP_ICON }
            val provider = constructor.newInstance(lambda)
            field.set(customHeader, provider)
            customHeader.repaint()
        } catch (_: Throwable) {
            // Non-fatal if CustomHeader layout differs
        }
    }

    /**
     * Unregisters global AWT listener to release UI references on shutdown.
     */
    fun dispose() {
        awtEventListener?.let { listener ->
            runCatching { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
            awtEventListener = null
        }
        isInitialized = false
    }

    /**
     * Substitutes known upstream branding substrings with Jörmungandr equivalents.
     */
    fun rebrandText(text: String): String {
        var result = text
        for ((pattern, replacement) in REPLACEMENT_MAP) {
            if (result.contains(pattern)) {
                result = result.replace(pattern, replacement)
            }
        }
        return result
    }

    private fun setFieldValue(clazz: Class<*>, target: Any, fieldName: String, value: Any?) {
        try {
            val field: Field = clazz.getDeclaredField(fieldName)
            field.isAccessible = true
            field.set(target, value)
        } catch (_: NoSuchFieldException) {
            try {
                for (f in clazz.declaredFields) {
                    if (f.name.equals(fieldName, ignoreCase = true)) {
                        f.isAccessible = true
                        f.set(target, value)
                        return
                    }
                }
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            LOG.warn("Could not set field '$fieldName' on ${clazz.name}", e)
        }
    }
}
