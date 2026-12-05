package dev.nzvora.linkora.extension.hooklab

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Extension-owned DevTools UI launched explicitly by Linkora (via OPEN_ACTION)
 * or standalone for webhook sink capture and localhost API testing.
 */
class HookLabActivity : Activity() {
    private enum class Tab { OVERVIEW, FEED, INSPECT, REPLAY }

    private lateinit var kit: HookLabUiKit
    private lateinit var rootLayout: LinearLayout
    private lateinit var headerContainer: LinearLayout
    private lateinit var bodyScroll: ScrollView
    private lateinit var bodyContainer: LinearLayout
    private lateinit var bottomNav: LinearLayout

    // Preserved live sub-containers for search & replay without losing EditText focus
    private var feedListContainer: LinearLayout? = null
    private var replayResultContainer: LinearLayout? = null

    private var activeTab = Tab.OVERVIEW
    private var selectedCaptureId: Long? = null
    private var inspectResponseTab = false
    private var feedFilter = "ALL"
    private var feedQuery = ""
    private var manualPortOpen = false

    private var builderMethod = "POST"
    private var builderPath = "/_hook/test"
    private var builderHeadersJson = "{\n  \"Content-Type\": \"application/json\",\n  \"X-HookLab-Source\": \"replay\"\n}"
    private var builderBody = "{\n  \"event\": \"order.paid\",\n  \"orderId\": \"ORD-9042\",\n  \"amount\": 2499\n}"
    private var lastReplayResult: ReplayResult? = null
    private var replayInFlight = false
    private var selfTestInFlight = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val storeListener: () -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                refreshOnStoreChange()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kit = HookLabUiKit(this)
        applyIncomingProject(intent)
        HookLabStore.captures(this).firstOrNull()?.let { selectedCaptureId = it.id }

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        headerContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(20))
        }
        bodyScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(bodyContainer)
        }
        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(10))
        }

        rootLayout.addView(headerContainer)
        rootLayout.addView(bodyScroll)
        rootLayout.addView(bottomNav)
        setContentView(rootLayout)
        renderScreen()
    }

    override fun onStart() {
        super.onStart()
        HookLabStore.addListener(storeListener)
    }

    override fun onStop() {
        HookLabStore.removeListener(storeListener)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIncomingProject(intent)
        renderScreen()
    }

    private fun refreshOnStoreChange() {
        val snap = HookLabStore.snapshot(this)
        val p = HookLabPalette.forDarkMode(snap.darkTheme)
        renderHeader(snap, p)
        renderBottomNav(snap, p)
        when (activeTab) {
            Tab.OVERVIEW, Tab.INSPECT -> renderBody(snap, p)
            Tab.FEED -> feedListContainer?.let { renderFeedItems(it, p) } ?: renderBody(snap, p)
            Tab.REPLAY -> replayResultContainer?.let { renderReplayResultCard(it, p) }
        }
    }

    private fun renderScreen() {
        val snap = HookLabStore.snapshot(this)
        val p = HookLabPalette.forDarkMode(snap.darkTheme)
        rootLayout.setBackgroundColor(p.bg)
        renderHeader(snap, p)
        renderBody(snap, p)
        renderBottomNav(snap, p)
    }

    private fun renderHeader(snap: HookLabSnapshot, p: HookLabPalette) {
        headerContainer.removeAllViews()
        headerContainer.setBackgroundColor(p.card)
        headerContainer.setPadding(kit.dp(14), kit.dp(14), kit.dp(14), kit.dp(12))

        val topRow = kit.row().apply {
            val badge = kit.label("HL", p.primaryFg, sizeSp = 13f, bold = true).apply {
                gravity = Gravity.CENTER
                background = kit.roundedBox(p.primary, radiusDp = 10)
                layoutParams = LinearLayout.LayoutParams(kit.dp(34), kit.dp(34))
            }
            addView(badge)
            addView(kit.hSpacer(10))

            val titleCol = LinearLayout(this@HookLabActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(kit.singleLine(kit.label("HookLab", p.fg, sizeSp = 16f, bold = true)))
                val sub = if (snap.localPort in 1..65535) {
                    "${snap.projectName.ifBlank { "Linkora project" }} · :${snap.localPort}"
                } else {
                    "Standalone Webhook Lab"
                }
                addView(kit.singleLine(kit.label(sub, p.muted, sizeSp = 12f)))
            }
            addView(titleCol)

            val themeBtn = kit.button(
                text = if (snap.darkTheme) "Light" else "Dark",
                fg = p.fg,
                bg = p.cardAlt,
                strokeColor = p.border,
                radiusDp = 999,
            ) {
                HookLabStore.setDarkTheme(this@HookLabActivity, !snap.darkTheme)
                renderScreen()
            }
            addView(themeBtn)
            addView(kit.hSpacer(6))

            val statusFg = if (snap.proxyRunning) p.success else p.muted
            val statusBg = if (snap.proxyRunning) p.successBg else p.cardAlt
            val statusLabel = if (snap.proxyRunning) "Live :${snap.proxyPort}" else "Paused"
            val statusBtn = kit.button(statusLabel, statusFg, statusBg, radiusDp = 999) {
                toggleProxy(snap)
            }
            addView(statusBtn)
        }
        headerContainer.addView(topRow)

        val divider = View(this).apply {
            setBackgroundColor(p.border)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, kit.dp(1).coerceAtLeast(1))
        }
        headerContainer.addView(kit.spacer(10))
        headerContainer.addView(divider)
    }

    private fun renderBody(snap: HookLabSnapshot, p: HookLabPalette) {
        feedListContainer = null
        replayResultContainer = null
        bodyContainer.removeAllViews()
        when (activeTab) {
            Tab.OVERVIEW -> renderOverviewTab(snap, p)
            Tab.FEED -> renderFeedTab(p)
            Tab.INSPECT -> renderInspectTab(snap, p)
            Tab.REPLAY -> renderReplayTab(snap, p)
        }
    }

    private fun renderOverviewTab(snap: HookLabSnapshot, p: HookLabPalette) {
        // 1. Linkora Host Target Card
        val hostCard = kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.label("LINKORA HOST TARGET", p.muted, sizeSp = 12f, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                val brokered = snap.localPort in 1..65535 && snap.projectSource == HookLabSnapshot.SOURCE_LINKORA
                addView(
                    kit.pill(
                        text = when {
                            brokered -> "Brokered"
                            snap.localPort in 1..65535 -> "Manual"
                            else -> "Standalone"
                        },
                        fg = if (snap.localPort in 1..65535) p.success else p.warn,
                        bg = if (snap.localPort in 1..65535) p.successBg else p.warnBg,
                    ),
                )
            })
            addView(kit.spacer(8))
            if (snap.localPort in 1..65535) {
                addView(kit.label(snap.projectName.ifBlank { "Local Project" }, p.fg, sizeSp = 16f, bold = true))
                addView(kit.spacer(2))
                addView(kit.label("http://127.0.0.1:${snap.localPort}", p.muted, sizeSp = 12f, mono = true))
            } else {
                addView(kit.label("No Linkora project port bound", p.fg, sizeSp = 14f, bold = true))
                addView(kit.spacer(4))
                addView(
                    kit.label(
                        "Open HookLab from a running Linkora project, use Webhook Sink mode (/_hook/*), or set a manual localhost port below.",
                        p.muted,
                        sizeSp = 12f,
                    ),
                )
            }
            addView(kit.spacer(10))
            addView(kit.button(
                text = if (manualPortOpen) "Hide Manual Target" else "Set Manual Target Port",
                fg = p.fg,
                bg = p.cardAlt,
                strokeColor = p.border,
            ) {
                manualPortOpen = !manualPortOpen
                renderBody(HookLabStore.snapshot(this@HookLabActivity), p)
            })
            if (manualPortOpen) {
                addView(kit.spacer(10))
                val nameInput = kit.input(p, "Project name (optional)", snap.projectName.ifBlank { "Local App" })
                val portInput = kit.input(
                    p,
                    "Local port (e.g. 3000)",
                    if (snap.localPort in 1..65535) snap.localPort.toString() else "3000",
                    mono = true,
                ).apply { inputType = InputType.TYPE_CLASS_NUMBER }
                addView(nameInput)
                addView(kit.spacer(8))
                addView(portInput)
                addView(kit.spacer(8))
                addView(kit.button("Save Target", p.primaryFg, p.primary) {
                    val port = portInput.text.toString().trim().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        toast("Enter a valid port (1..65535)")
                        return@button
                    }
                    HookLabStore.applyHostProject(
                        this@HookLabActivity,
                        projectId = "manual-$port",
                        projectName = nameInput.text.toString().ifBlank { "Manual :$port" },
                        localPort = port,
                        source = HookLabSnapshot.SOURCE_MANUAL,
                    )
                    manualPortOpen = false
                    ProxyCaptureService.sendAction(this@HookLabActivity, ProxyCaptureService.ACTION_REFRESH)
                    toast("Target saved: 127.0.0.1:$port")
                })
            }
        }
        bodyContainer.addView(hostCard)

        // 2. Capture Proxy Service Card
        val proxyCard = kit.card(p).apply {
            addView(kit.row().apply {
                val infoCol = LinearLayout(this@HookLabActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(kit.label("Capture Proxy Service", p.fg, sizeSp = 15f, bold = true))
                    val targetDesc = when {
                        snap.captureMode == CaptureMode.SINK -> "Webhook Sink"
                        snap.localPort in 1..65535 -> ":${snap.localPort}"
                        else -> "No Target"
                    }
                    addView(kit.label("127.0.0.1:${snap.proxyPort} -> $targetDesc", p.muted, sizeSp = 12f, mono = true))
                }
                addView(infoCol)
                addView(
                    kit.button(
                        text = if (snap.proxyRunning) "Stop" else "Start",
                        fg = if (snap.proxyRunning) p.err else p.primaryFg,
                        bg = if (snap.proxyRunning) p.errBg else p.primary,
                    ) { toggleProxy(snap) },
                )
            })

            if (snap.proxyError.isNotBlank()) {
                addView(kit.spacer(8))
                addView(kit.label(snap.proxyError, p.err, sizeSp = 12f))
            }

            addView(kit.spacer(10))
            addView(kit.row().apply {
                val fwdSelected = snap.captureMode == CaptureMode.FORWARD
                val fwdBtn = kit.button(
                    text = "Proxy Forward\nLog + forward",
                    fg = if (fwdSelected) p.primary else p.fg,
                    bg = if (fwdSelected) p.primarySoft else p.cardAlt,
                    strokeColor = if (fwdSelected) p.primary else p.border,
                ) {
                    HookLabStore.setCaptureMode(this@HookLabActivity, CaptureMode.FORWARD)
                    ProxyCaptureService.sendAction(this@HookLabActivity, ProxyCaptureService.ACTION_REFRESH)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val sinkBtn = kit.button(
                    text = "Webhook Sink\n202 & inspect",
                    fg = if (!fwdSelected) p.primary else p.fg,
                    bg = if (!fwdSelected) p.primarySoft else p.cardAlt,
                    strokeColor = if (!fwdSelected) p.primary else p.border,
                ) {
                    HookLabStore.setCaptureMode(this@HookLabActivity, CaptureMode.SINK)
                    ProxyCaptureService.sendAction(this@HookLabActivity, ProxyCaptureService.ACTION_REFRESH)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                addView(fwdBtn)
                addView(kit.hSpacer(8))
                addView(sinkBtn)
            })

            addView(kit.spacer(10))
            addView(kit.row().apply {
                addView(kit.label("Proxy Port:", p.muted, sizeSp = 12f, bold = true))
                addView(kit.hSpacer(8))
                listOf(8890, 8891, 8892).forEach { port ->
                    val selected = snap.proxyPort == port
                    addView(
                        kit.button(
                            text = port.toString(),
                            fg = if (selected) p.primaryFg else p.fg,
                            bg = if (selected) p.primary else p.cardAlt,
                            strokeColor = if (selected) p.primary else p.border,
                            radiusDp = 10,
                        ) {
                            HookLabStore.setProxyPort(this@HookLabActivity, port)
                            if (snap.proxyRunning) {
                                ProxyCaptureService.sendAction(this@HookLabActivity, ProxyCaptureService.ACTION_START)
                            }
                        }.apply {
                            setPadding(kit.dp(10), kit.dp(6), kit.dp(10), kit.dp(6))
                        },
                    )
                    addView(kit.hSpacer(6))
                }
            })

            addView(kit.spacer(10))
            val displayedHookUrl = if (snap.requireAuthToken) {
                "http://127.0.0.1:${snap.proxyPort}/_hook/test?token=••••••"
            } else {
                "http://127.0.0.1:${snap.proxyPort}/_hook/test"
            }
            val copyableHookUrl = if (snap.requireAuthToken) {
                "http://127.0.0.1:${snap.proxyPort}/_hook/test?token=${snap.proxyAuthToken}"
            } else {
                "http://127.0.0.1:${snap.proxyPort}/_hook/test"
            }
            addView(kit.row().apply {
                background = kit.roundedBox(p.cardAlt, p.border, radiusDp = 12)
                setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
                addView(kit.singleLine(kit.label(displayedHookUrl, p.fg, sizeSp = 12f, mono = true)).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.hSpacer(8))
                addView(kit.button("Copy", p.primary, p.primarySoft, radiusDp = 8) {
                    copyText("Webhook URL", copyableHookUrl)
                }.apply { setPadding(kit.dp(10), kit.dp(6), kit.dp(10), kit.dp(6)) })
            })

            addView(kit.spacer(8))
            addView(kit.row().apply {
                background = kit.roundedBox(p.cardAlt, p.border, radiusDp = 12)
                setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
                val tokenCol = LinearLayout(this@HookLabActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(kit.label("Proxy Token (${HookLabFormatter.PROXY_AUTH_HEADER})", p.fg, sizeSp = 12f, bold = true))
                    val preview = if (snap.requireAuthToken) {
                        "${snap.proxyAuthToken.take(6)}•••••• (required on 127.0.0.1)"
                    } else {
                        "Disabled — any local app on device can call proxy"
                    }
                    addView(kit.singleLine(kit.label(preview, if (snap.requireAuthToken) p.muted else p.warn, sizeSp = 12f)))
                }
                addView(tokenCol)
                addView(kit.hSpacer(6))
                addView(kit.button("Copy", p.fg, p.card, strokeColor = p.border, radiusDp = 8) {
                    copyText("Proxy Token", snap.proxyAuthToken)
                }.apply { setPadding(kit.dp(9), kit.dp(6), kit.dp(9), kit.dp(6)) })
                addView(kit.hSpacer(6))
                addView(kit.button("Rotate", p.fg, p.card, strokeColor = p.border, radiusDp = 8) {
                    HookLabStore.rotateAuthToken(this@HookLabActivity)
                    toast("Rotated proxy auth token")
                }.apply { setPadding(kit.dp(9), kit.dp(6), kit.dp(9), kit.dp(6)) })
            })

            addView(kit.spacer(10))
            addView(
                kit.button(
                    text = if (selfTestInFlight) "Starting proxy & testing..." else "Send Local Test Webhook to Proxy",
                    fg = p.primaryFg,
                    bg = p.primary,
                ) {
                    if (!selfTestInFlight) sendSelfTestWebhook(snap)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }
        bodyContainer.addView(proxyCard)

        // 3. Stats Row
        val statsRow = kit.row().apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = kit.dp(10) }
            addView(statCard(p, snap.totalCaptured.toString(), "Captured", p.fg))
            addView(kit.hSpacer(8))
            addView(statCard(p, snap.errorCount.toString(), "4xx / 5xx", if (snap.errorCount > 0) p.err else p.success))
            addView(kit.hSpacer(8))
            addView(statCard(p, "${snap.avgLatencyMs}ms", "Avg RTT", p.fg))
        }
        bodyContainer.addView(statsRow)

        // 4. Recent Traffic Card
        val recent = HookLabStore.captures(this).take(3)
        val recentCard = kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.label("Recent Traffic", p.fg, sizeSp = 13f, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.label("View all ->", p.primary, sizeSp = 12f, bold = true).apply {
                    setOnClickListener {
                        activeTab = Tab.FEED
                        renderScreen()
                    }
                })
            })
            addView(kit.spacer(8))
            if (recent.isEmpty()) {
                addView(
                    kit.label(
                        "No captured requests yet. Start the proxy and tap \"Send Local Test Webhook\" or point traffic to :${snap.proxyPort}.",
                        p.muted,
                        sizeSp = 12f,
                    ),
                )
            } else {
                recent.forEach { item ->
                    addView(captureRowView(item, p, compact = true))
                    addView(kit.spacer(6))
                }
            }
        }
        bodyContainer.addView(recentCard)

        // 5. Security Controls Card (On-Disk Redaction + Localhost Auth)
        val securityCard = kit.card(p).apply {
            addView(kit.row().apply {
                val col = LinearLayout(this@HookLabActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(kit.label("Redact Secrets Before Storage", p.fg, sizeSp = 13f, bold = true))
                    addView(
                        kit.label(
                            "Scrubs Authorization, cookies, signatures & token fields before saving to disk",
                            p.muted,
                            sizeSp = 12f,
                        ),
                    )
                }
                addView(col)
                addView(
                    kit.button(
                        text = if (snap.redactSecrets) "ON" else "OFF",
                        fg = if (snap.redactSecrets) p.success else p.warn,
                        bg = if (snap.redactSecrets) p.successBg else p.warnBg,
                        radiusDp = 999,
                    ) {
                        HookLabStore.setRedactSecrets(this@HookLabActivity, !snap.redactSecrets)
                    },
                )
            })

            addView(kit.spacer(12))
            addView(kit.row().apply {
                val col = LinearLayout(this@HookLabActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(kit.label("Require Proxy Auth Token", p.fg, sizeSp = 13f, bold = true))
                    addView(
                        kit.label(
                            "Rejects unauthenticated local apps on 127.0.0.1 with 401 Unauthorized",
                            p.muted,
                            sizeSp = 12f,
                        ),
                    )
                }
                addView(col)
                addView(
                    kit.button(
                        text = if (snap.requireAuthToken) "ON" else "OFF",
                        fg = if (snap.requireAuthToken) p.success else p.warn,
                        bg = if (snap.requireAuthToken) p.successBg else p.warnBg,
                        radiusDp = 999,
                    ) {
                        HookLabStore.setRequireAuthToken(this@HookLabActivity, !snap.requireAuthToken)
                    },
                )
            })
        }
        bodyContainer.addView(securityCard)
    }

    private fun statCard(p: HookLabPalette, value: String, caption: String, valueColor: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = kit.roundedBox(p.card, p.border, radiusDp = 16)
            setPadding(kit.dp(10), kit.dp(12), kit.dp(10), kit.dp(12))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(kit.label(value, valueColor, sizeSp = 18f, bold = true))
            addView(kit.spacer(2))
            addView(kit.label(caption, p.muted, sizeSp = 12f))
        }

    private fun renderFeedTab(p: HookLabPalette) {
        val controlsRow = kit.row().apply {
            val searchInput = kit.input(p, "Filter path (e.g. /webhooks)...", feedQuery).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        feedQuery = s?.toString().orEmpty()
                        feedListContainer?.let { renderFeedItems(it, p) }
                    }
                })
            }
            addView(searchInput)
            addView(kit.hSpacer(8))
            addView(kit.button("Clear", p.muted, p.card, strokeColor = p.border) {
                HookLabStore.clearCaptures(this@HookLabActivity)
                selectedCaptureId = null
                toast("Cleared capture log")
            })
        }
        bodyContainer.addView(controlsRow)
        bodyContainer.addView(kit.spacer(10))

        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            val filterRow = kit.row()
            listOf("ALL" to "ALL", "POST" to "POST", "GET" to "GET", "ERRORS" to "4xx/5xx").forEach { (key, title) ->
                val active = feedFilter == key
                filterRow.addView(
                    kit.button(
                        text = title,
                        fg = if (active) p.primaryFg else p.muted,
                        bg = if (active) p.primary else p.card,
                        strokeColor = if (active) p.primary else p.border,
                        radiusDp = 10,
                    ) {
                        feedFilter = key
                        renderScreen()
                    }.apply { setPadding(kit.dp(12), kit.dp(7), kit.dp(12), kit.dp(7)) },
                )
                filterRow.addView(kit.hSpacer(6))
            }
            addView(filterRow)
        }
        bodyContainer.addView(filterScroll)
        bodyContainer.addView(kit.spacer(10))

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        feedListContainer = listContainer
        bodyContainer.addView(listContainer)
        renderFeedItems(listContainer, p)
    }

    private fun renderFeedItems(container: LinearLayout, p: HookLabPalette) {
        container.removeAllViews()
        val all = HookLabStore.captures(this)
        val filtered = all.filter { item ->
            val matchFilter = when (feedFilter) {
                "POST" -> item.method == "POST"
                "GET" -> item.method == "GET"
                "ERRORS" -> item.statusCode >= 400
                else -> true
            }
            val q = feedQuery.trim().lowercase()
            val matchQuery = q.isEmpty() || item.path.lowercase().contains(q) || item.method.lowercase().contains(q)
            matchFilter && matchQuery
        }
        if (filtered.isEmpty()) {
            container.addView(kit.card(p).apply {
                addView(kit.label("No matching captured requests", p.fg, sizeSp = 14f, bold = true))
                addView(kit.spacer(4))
                addView(
                    kit.label(
                        "Start the proxy in Home and send a local request or webhook to 127.0.0.1:${HookLabStore.snapshot(this@HookLabActivity).proxyPort}.",
                        p.muted,
                        sizeSp = 12f,
                    ),
                )
            })
            return
        }
        filtered.forEach { item ->
            container.addView(captureRowView(item, p, compact = false))
            container.addView(kit.spacer(8))
        }
    }

    private fun captureRowView(item: CapturedExchange, p: HookLabPalette, compact: Boolean): LinearLayout {
        val (mFg, mBg) = p.methodColors(item.method)
        val (sFg, sBg) = p.statusColors(item.statusCode)
        val selected = !compact && item.id == selectedCaptureId
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.roundedBox(
                fillColor = if (compact) p.cardAlt else p.card,
                strokeColor = if (selected) p.primary else p.border,
                radiusDp = if (compact) 12 else 16,
            )
            val pad = if (compact) kit.dp(10) else kit.dp(12)
            setPadding(pad, pad, pad, pad)
            setOnClickListener {
                selectedCaptureId = item.id
                activeTab = Tab.INSPECT
                renderScreen()
            }

            addView(kit.row().apply {
                addView(kit.pill(item.method, mFg, mBg, mono = true))
                addView(kit.hSpacer(8))
                addView(kit.singleLine(kit.label(item.path, p.fg, sizeSp = 13f, bold = true, mono = true)).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.hSpacer(8))
                addView(kit.pill(item.statusCode.toString(), sFg, sBg, mono = true))
            })

            if (!compact) {
                addView(kit.spacer(6))
                addView(kit.row().apply {
                    addView(kit.label(item.modeLabel, p.muted, sizeSp = 12f).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(kit.label("${item.latencyMs}ms · ${item.timeLabel}", p.muted, sizeSp = 12f, mono = true))
                })
            }
        }
    }

    private fun renderInspectTab(snap: HookLabSnapshot, p: HookLabPalette) {
        val captures = HookLabStore.captures(this)
        val item = selectedCaptureId?.let { id -> captures.firstOrNull { it.id == id } } ?: captures.firstOrNull()
        if (item == null) {
            bodyContainer.addView(kit.card(p).apply {
                addView(kit.label("Nothing selected to inspect", p.fg, sizeSp = 15f, bold = true))
                addView(kit.spacer(4))
                addView(kit.label("Capture a request first, then select it from Feed to inspect headers and JSON payloads.", p.muted, sizeSp = 12f))
            })
            return
        }
        selectedCaptureId = item.id
        val (mFg, mBg) = p.methodColors(item.method)
        val (sFg, sBg) = p.statusColors(item.statusCode)

        bodyContainer.addView(kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.pill(item.method, mFg, mBg, mono = true))
                addView(kit.hSpacer(6))
                addView(kit.pill(item.statusCode.toString(), sFg, sBg, mono = true))
                addView(kit.hSpacer(8))
                addView(kit.label("${item.latencyMs}ms", p.muted, sizeSp = 12f, mono = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.label("#${item.id} · ${item.timeLabel}", p.muted, sizeSp = 12f, mono = true))
            })
            addView(kit.spacer(8))
            addView(kit.label(item.path, p.fg, sizeSp = 13f, bold = true, mono = true))
            addView(kit.spacer(12))
            addView(kit.row().apply {
                addView(
                    kit.button("Edit & Replay", p.primaryFg, p.primary) {
                        builderMethod = item.method
                        builderPath = item.path
                        builderHeadersJson = HookLabFormatter.formatHeadersJson(item.requestHeaders)
                        builderBody = HookLabFormatter.prettyBody(item.requestBody).let {
                            if (it == "(empty body)") "" else it
                        }
                        lastReplayResult = null
                        activeTab = Tab.REPLAY
                        renderScreen()
                    }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
                )
                addView(kit.hSpacer(8))
                addView(
                    kit.button("Copy as cURL", p.fg, p.cardAlt, strokeColor = p.border) {
                        val port = if (snap.localPort in 1..65535) snap.localPort else snap.proxyPort
                        val curl = HookLabFormatter.buildCurl("http://127.0.0.1:$port", item, snap.redactSecrets)
                        copyText("cURL command", curl)
                    }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
                )
            })
        })

        // Request / Response Switch
        val switchBox = kit.row().apply {
            background = kit.roundedBox(p.cardAlt, p.border, radiusDp = 12)
            setPadding(kit.dp(4), kit.dp(4), kit.dp(4), kit.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = kit.dp(10) }

            addView(
                kit.button(
                    text = "Request",
                    fg = if (!inspectResponseTab) p.fg else p.muted,
                    bg = if (!inspectResponseTab) p.card else 0x00000000,
                    radiusDp = 10,
                ) {
                    inspectResponseTab = false
                    renderBody(HookLabStore.snapshot(this@HookLabActivity), p)
                }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            )
            addView(
                kit.button(
                    text = "Response",
                    fg = if (inspectResponseTab) p.fg else p.muted,
                    bg = if (inspectResponseTab) p.card else 0x00000000,
                    radiusDp = 10,
                ) {
                    inspectResponseTab = true
                    renderBody(HookLabStore.snapshot(this@HookLabActivity), p)
                }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            )
        }
        bodyContainer.addView(switchBox)

        val headers = if (inspectResponseTab) item.responseHeaders else item.requestHeaders
        val rawBody = if (inspectResponseTab) item.responseBody else item.requestBody

        bodyContainer.addView(kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.label("HEADERS", p.muted, sizeSp = 12f, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.label(if (snap.redactSecrets) "Redacted on disk" else "Raw", p.muted, sizeSp = 12f))
            })
            addView(kit.spacer(6))
            addView(
                kit.label(HookLabFormatter.maskHeaders(headers, snap.redactSecrets), p.fg, sizeSp = 12f, mono = true).apply {
                    setTextIsSelectable(true)
                },
            )
        })

        bodyContainer.addView(kit.card(p).apply {
            val suffix = if (item.truncated) " (TRUNCATED)" else ""
            addView(kit.label("BODY$suffix", p.muted, sizeSp = 12f, bold = true))
            addView(kit.spacer(6))
            addView(
                kit.label(HookLabFormatter.prettyBody(rawBody), p.fg, sizeSp = 12f, mono = true).apply {
                    setTextIsSelectable(true)
                },
            )
        })
    }

    private fun renderReplayTab(snap: HookLabSnapshot, p: HookLabPalette) {
        val targetPort = if (snap.localPort in 1..65535) snap.localPort else snap.proxyPort
        val targetBase = "http://127.0.0.1:$targetPort"

        val formCard = kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.label("TARGET RUNTIME", p.muted, sizeSp = 12f, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.label(targetBase, p.success, sizeSp = 12f, bold = true, mono = true))
            })
            addView(kit.spacer(10))

            val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE")
            val methodSpinner = Spinner(this@HookLabActivity).apply {
                background = kit.roundedBox(p.cardAlt, p.border, radiusDp = 12)
                adapter = ArrayAdapter(this@HookLabActivity, android.R.layout.simple_spinner_dropdown_item, methods)
                setSelection(methods.indexOf(builderMethod).coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        builderMethod = methods[pos]
                        (view as? TextView)?.setTextColor(p.fg)
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }
            val pathInput = kit.input(p, "/api/endpoint", builderPath, mono = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addTextChangedListener(simpleWatcher { builderPath = it })
            }
            addView(kit.row().apply {
                addView(methodSpinner)
                addView(kit.hSpacer(8))
                addView(pathInput)
            })

            addView(kit.spacer(10))
            addView(kit.label("HEADERS (JSON)", p.muted, sizeSp = 12f, bold = true))
            addView(kit.spacer(4))
            addView(kit.input(p, "{\"Content-Type\":\"application/json\"}", builderHeadersJson, mono = true, minLines = 3, maxLines = 8).apply {
                addTextChangedListener(simpleWatcher { builderHeadersJson = it })
            })

            addView(kit.spacer(10))
            addView(kit.label("BODY", p.muted, sizeSp = 12f, bold = true))
            addView(kit.spacer(4))
            addView(kit.input(p, "{\"hello\":\"world\"}", builderBody, mono = true, minLines = 4, maxLines = 10).apply {
                addTextChangedListener(simpleWatcher { builderBody = it })
            })

            addView(kit.spacer(12))
            addView(
                kit.button(
                    text = if (replayInFlight) "Sending..." else "Send Request to 127.0.0.1:$targetPort",
                    fg = p.primaryFg,
                    bg = p.primary,
                ) {
                    if (!replayInFlight) executeReplay(targetBase)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                },
            )
        }
        bodyContainer.addView(formCard)

        val resBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        replayResultContainer = resBox
        bodyContainer.addView(resBox)
        renderReplayResultCard(resBox, p)
    }

    private fun renderReplayResultCard(container: LinearLayout, p: HookLabPalette) {
        container.removeAllViews()
        val result = lastReplayResult
        if (result == null) {
            container.addView(kit.card(p).apply {
                addView(
                    kit.label(
                        "Edit headers or JSON above and tap Send Request to test Linkora's localhost runtime. Replayed calls are also logged to Feed.",
                        p.muted,
                        sizeSp = 12f,
                    ),
                )
            })
            return
        }
        val (sFg, sBg) = p.statusColors(result.statusCode)
        container.addView(kit.card(p).apply {
            addView(kit.row().apply {
                addView(kit.label("LIVE RESPONSE", p.fg, sizeSp = 12f, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(kit.pill(result.statusCode.toString(), sFg, sBg, mono = true))
                addView(kit.hSpacer(8))
                addView(kit.label("${result.latencyMs}ms", p.muted, sizeSp = 12f, mono = true))
            })
            addView(kit.spacer(8))
            addView(kit.label(HookLabFormatter.prettyBody(result.body), p.fg, sizeSp = 12f, mono = true).apply {
                setTextIsSelectable(true)
            })
        })
    }

    private fun renderBottomNav(snap: HookLabSnapshot, p: HookLabPalette) {
        bottomNav.removeAllViews()
        bottomNav.setBackgroundColor(p.card)
        val entries = listOf(
            Tab.OVERVIEW to "Home",
            Tab.FEED to "Feed (${snap.totalCaptured})",
            Tab.INSPECT to "Inspect",
            Tab.REPLAY to "Replay",
        )
        entries.forEach { (tab, title) ->
            val active = activeTab == tab
            bottomNav.addView(
                kit.button(
                    text = title,
                    fg = if (active) p.primary else p.muted,
                    bg = if (active) p.primarySoft else 0x00000000,
                    radiusDp = 12,
                ) {
                    activeTab = tab
                    renderScreen()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
        }
    }

    private fun startProxyService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
        }
        ProxyCaptureService.sendAction(this, ProxyCaptureService.ACTION_START)
    }

    private fun toggleProxy(snap: HookLabSnapshot) {
        if (snap.proxyRunning) {
            ProxyCaptureService.sendAction(this, ProxyCaptureService.ACTION_STOP)
            return
        }
        startProxyService()
    }

    private fun sendSelfTestWebhook(snap: HookLabSnapshot) {
        selfTestInFlight = true
        renderScreen()
        val startedInitially = snap.proxyRunning
        if (!startedInitially) {
            startProxyService()
        }
        thread(name = "hooklab-selftest", isDaemon = true) {
            val current = if (startedInitially) {
                HookLabStore.snapshot(this)
            } else {
                HookLabStore.awaitProxyStarted(this, timeoutMs = 5_000L)
            }
            if (!current.proxyRunning) {
                mainHandler.post {
                    selfTestInFlight = false
                    renderScreen()
                    toast(current.proxyError.ifBlank { "Proxy did not confirm startup within 5s" })
                }
                return@thread
            }

            val payload = JSONObject().apply {
                put("event", "hooklab.selftest")
                put("project", current.projectName.ifBlank { "standalone" })
                put("timestampMs", System.currentTimeMillis())
            }.toString(2)
            val headers = linkedMapOf(
                "Content-Type" to "application/json",
                "X-Webhook-Secret" to "demo_secret_token_1234",
            )
            if (current.requireAuthToken && current.proxyAuthToken.isNotBlank()) {
                headers[HookLabFormatter.PROXY_AUTH_HEADER] = current.proxyAuthToken
            }
            val res = HttpReplayClient.execute(
                baseUrl = "http://127.0.0.1:${current.proxyPort}",
                request = ReplayRequest(
                    method = "POST",
                    path = "/_hook/test",
                    headers = headers,
                    body = payload,
                ),
            )
            mainHandler.post {
                selfTestInFlight = false
                renderScreen()
                toast("Webhook test sent -> HTTP ${res.statusCode}")
            }
        }
    }

    private fun executeReplay(targetBase: String) {
        val parsedHeaders = try {
            HookLabFormatter.parseHeadersJson(builderHeadersJson)
        } catch (e: Exception) {
            toast("Invalid headers JSON: ${e.message}")
            return
        }
        val snapBefore = HookLabStore.snapshot(this)
        val wireHeaders = LinkedHashMap<String, String>(parsedHeaders)
        val targetsProxy = targetBase == "http://127.0.0.1:${snapBefore.proxyPort}"
        if (targetsProxy && snapBefore.requireAuthToken && snapBefore.proxyAuthToken.isNotBlank() &&
            wireHeaders.keys.none { it.equals(HookLabFormatter.PROXY_AUTH_HEADER, ignoreCase = true) }
        ) {
            wireHeaders[HookLabFormatter.PROXY_AUTH_HEADER] = snapBefore.proxyAuthToken
        }

        replayInFlight = true
        val p = HookLabPalette.forDarkMode(snapBefore.darkTheme)
        renderBody(snapBefore, p)

        val req = ReplayRequest(
            method = builderMethod,
            path = builderPath.ifBlank { "/" },
            headers = wireHeaders,
            body = builderBody,
        )
        thread(name = "hooklab-replay", isDaemon = true) {
            val result = HttpReplayClient.execute(targetBase, req)
            val now = System.currentTimeMillis()
            val exchange = CapturedExchange(
                id = HookLabStore.nextCaptureId(this),
                timestampMs = now,
                timeLabel = HookLabFormatter.formatTime(now),
                method = req.method,
                path = req.path,
                statusCode = result.statusCode,
                latencyMs = result.latencyMs,
                modeLabel = "Replay -> $targetBase",
                requestHeaders = parsedHeaders,
                requestBody = req.body,
                responseHeaders = result.headers,
                responseBody = result.body,
            )
            HookLabStore.recordCapture(this, exchange)
            mainHandler.post {
                replayInFlight = false
                lastReplayResult = result
                selectedCaptureId = exchange.id
                val snap = HookLabStore.snapshot(this)
                val pal = HookLabPalette.forDarkMode(snap.darkTheme)
                replayResultContainer?.let { renderReplayResultCard(it, pal) }
                renderBottomNav(snap, pal)
            }
        }
    }

    private fun applyIncomingProject(source: Intent?) {
        if (source == null) return
        fun extra(vararg names: String): String =
            names.firstNotNullOfOrNull { source.getStringExtra(it)?.takeIf(String::isNotBlank) }.orEmpty()

        val projectId = extra("projectId", "id")
        val projectName = extra("projectName", "name", "title")
        val projectUrl = extra("projectUrl", "runtimeUrl", "url")
        var localPort = listOf("localPort", "port").firstNotNullOfOrNull {
            source.getIntExtra(it, 0).takeIf { value -> value in 1..65535 }
        } ?: extra("localPort", "port").toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
        if (localPort == 0 && projectUrl.isNotBlank()) {
            localPort = HookLabFormatter.parsePortFromUrl(projectUrl) ?: 0
        }
        if (projectId.isBlank() && projectName.isBlank() && localPort == 0) return
        HookLabStore.applyHostProject(
            context = this,
            projectId = projectId,
            projectName = projectName,
            localPort = localPort,
            source = HookLabSnapshot.SOURCE_LINKORA,
        )
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChanged(s?.toString().orEmpty())
    }

    private fun copyText(label: String, value: String) {
        val manager = getSystemService(ClipboardManager::class.java)
        manager.setPrimaryClip(ClipData.newPlainText(label, value))
        toast("Copied $label")
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
