package com.fishfeeder.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智能投喂器 App：通过 WiFi（热点 FishFeeder）连接板子的 TCP 服务 192.168.4.1:8086，
 * 把 STATUS / FEED / SET1= / AUTO=ON 这些文字指令做成按钮。
 */
public class MainActivity extends Activity {

    private static final int C_SUB = 0xFF64748B;
    private static final int C_OK = 0xFF16A34A;
    private static final int C_WARN = 0xFFD97706;
    private static final int C_ERR = 0xFFDC2626;

    private EditText etIp, etPort;
    private Button btnConnect, btnRefresh, btnFeed, btnAutoToggle, btnWifi, btnHelp;
    private Button btnSet1, btnSet2, btnS1L1, btnS1L2, btnS2L1, btnS2L2;
    private Button btnSetL1, btnSetL2, btnClear;
    private TextView tvConnState, tvTime, tvNext, tvSlot1, tvSlot2, tvSlot1Time, tvSlot2Time;
    private TextView tvAuto, tvCount, tvL1Steps, tvL2Steps, tvL1StepsSet, tvL2StepsSet;
    private TextView tvClients, tvLog;
    private ScrollView svLog;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /* 连接/读线程池：每次连接一个线程，读循环阻塞在这条线程上 */
    private final ExecutorService connectPool = Executors.newCachedThreadPool();
    /* 写线程池：发送指令单独一条线程 */
    private final ExecutorService writePool = Executors.newSingleThreadExecutor();

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean connected = false;
    private volatile boolean wantConnected = false;
    private volatile boolean statusLogWanted = true;

    private final StringBuilder logBuf = new StringBuilder();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    /* 设备当前时间显示 / 是否已与手机（北京时间）对时 */
    private String boardTimeText = "—";
    private boolean boardSynced = true;
    /* 上一次把手机时间写给板子的时刻（毫秒），用于每 10 分钟自动重新对时 */
    private long lastTimeSyncMs = 0L;
    private static final long AUTO_RESYNC_MS = 10 * 60 * 1000L;

    private final Runnable autoRefresh = new Runnable() {
        @Override
        public void run() {
            if (connected && wantConnected) {
                /* 软件时钟靠晶振走，会慢慢偏；每 10 分钟自动按手机时间重新校一次 */
                if (System.currentTimeMillis() - lastTimeSyncMs >= AUTO_RESYNC_MS) {
                    syncPhoneTime(true);
                    statusLogWanted = true;
                } else {
                    statusLogWanted = false;
                }
                sendRaw("STATUS", true);
                ui.postDelayed(this, 5000);
            }
        }
    };

    /* 第 1 顿 / 第 2 顿的设定时间（HH:MM）、是否启用、以及这一顿用哪档分量（1/2，0=未知） */
    private String slot1Time = null, slot2Time = null;
    private boolean slot1On = false, slot2On = false;
    private int slot1Level = 0, slot2Level = 0;
    /* 两档分量各多少步（板子 Flash 里存的，0=还没从板子读到） */
    private int level1Steps = 0, level2Steps = 0;
    /* 自动投喂开关状态 */
    private boolean autoOn = true;

    private static final Pattern P_TIME = Pattern.compile("TIME=(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})");
    private static final Pattern P_EVENT_TIME = Pattern.compile("EVENT TIME=(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})");
    private static final Pattern P_NEXT = Pattern.compile("NEXT=(\\S+)");
    private static final Pattern P_NEXTDAY = Pattern.compile("NEXTDAY=(\\S+)");
    private static final Pattern P_AUTO = Pattern.compile("AUTO=(\\S+)");
    private static final Pattern P_SYNC = Pattern.compile("SYNC=(\\d)");
    private static final Pattern P_SLOT1 = Pattern.compile("SET1=(\\d{2}:\\d{2})\\s+(ON|OFF)");
    private static final Pattern P_SLOT2 = Pattern.compile("SET2=(\\d{2}:\\d{2})\\s+(ON|OFF)");
    private static final Pattern P_STEPS = Pattern.compile("STEPS=(\\d+)");
    private static final Pattern P_LEVEL = Pattern.compile("LEVEL=(\\d+)");
    /* L1= / L2= 前面不能紧跟字母，避免把 SL1= / SL2= 误当成 L1 / L2 */
    private static final Pattern P_L1 = Pattern.compile("(?<![A-Z])L1=(\\d+)");
    private static final Pattern P_L2 = Pattern.compile("(?<![A-Z])L2=(\\d+)");
    private static final Pattern P_SL1 = Pattern.compile("SL1=(\\d+)");
    private static final Pattern P_SL2 = Pattern.compile("SL2=(\\d+)");
    private static final Pattern P_COUNT = Pattern.compile("COUNT=(\\d+)");
    private static final Pattern P_CLIENTS = Pattern.compile("CLIENTS=(\\d+)");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etIp = (EditText) findViewById(R.id.etIp);
        etPort = (EditText) findViewById(R.id.etPort);

        btnConnect = (Button) findViewById(R.id.btnConnect);
        btnRefresh = (Button) findViewById(R.id.btnRefresh);
        btnFeed = (Button) findViewById(R.id.btnFeed);
        btnAutoToggle = (Button) findViewById(R.id.btnAutoToggle);
        btnWifi = (Button) findViewById(R.id.btnWifi);
        btnHelp = (Button) findViewById(R.id.btnHelp);
        btnSet1 = (Button) findViewById(R.id.btnSet1);
        btnSet2 = (Button) findViewById(R.id.btnSet2);
        btnS1L1 = (Button) findViewById(R.id.btnS1L1);
        btnS1L2 = (Button) findViewById(R.id.btnS1L2);
        btnS2L1 = (Button) findViewById(R.id.btnS2L1);
        btnS2L2 = (Button) findViewById(R.id.btnS2L2);
        btnSetL1 = (Button) findViewById(R.id.btnSetL1);
        btnSetL2 = (Button) findViewById(R.id.btnSetL2);
        btnClear = (Button) findViewById(R.id.btnClear);

        tvConnState = (TextView) findViewById(R.id.tvConnState);
        tvTime = (TextView) findViewById(R.id.tvTime);
        tvNext = (TextView) findViewById(R.id.tvNext);
        tvSlot1 = (TextView) findViewById(R.id.tvSlot1);
        tvSlot2 = (TextView) findViewById(R.id.tvSlot2);
        tvSlot1Time = (TextView) findViewById(R.id.tvSlot1Time);
        tvSlot2Time = (TextView) findViewById(R.id.tvSlot2Time);
        tvAuto = (TextView) findViewById(R.id.tvAuto);
        tvCount = (TextView) findViewById(R.id.tvCount);
        tvL1Steps = (TextView) findViewById(R.id.tvL1Steps);
        tvL2Steps = (TextView) findViewById(R.id.tvL2Steps);
        tvL1StepsSet = (TextView) findViewById(R.id.tvL1StepsSet);
        tvL2StepsSet = (TextView) findViewById(R.id.tvL2StepsSet);
        tvClients = (TextView) findViewById(R.id.tvClients);
        tvLog = (TextView) findViewById(R.id.tvLog);
        svLog = (ScrollView) findViewById(R.id.svLog);

        /* 按钮一律不拿焦点：点了之后 ScrollView 就不会自动滚到按钮位置，页面不再乱跳
         * （与布局里的 NoJumpScrollView 配合，双重保险；输入框 EditText 不受影响） */
        disableButtonFocus((View) findViewById(R.id.svRoot));

        btnConnect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (wantConnected) disconnect(); else doConnect();
            }
        });

        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                statusLogWanted = true;
                sendRaw("STATUS", false);
            }
        });

        btnFeed.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmFeed(); }
        });

        /* 自动投喂一个按钮切换开/关 */
        btnAutoToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean turnOn = !autoOn;
                setAutoView(turnOn);
                sendRaw(turnOn ? "AUTO=ON" : "AUTO=OFF", false);
                toast(turnOn ? "已开启自动投喂" : "已关闭自动投喂");
            }
        });

        btnWifi.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("WIFI?", false); }
        });

        btnHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("HELP", false); }
        });

        /* 第 1 顿 / 第 2 顿各自一个设置按钮 */
        btnSet1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { wheelSlotTime(0); }
        });
        btnSet2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { wheelSlotTime(1); }
        });

        /* 每一顿自己选一档/二档分量：第 1 顿、第 2 顿互不影响 */
        btnS1L1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendSlotLevel(0, 1); }
        });
        btnS1L2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendSlotLevel(0, 2); }
        });
        btnS2L1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendSlotLevel(1, 1); }
        });
        btnS2L2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendSlotLevel(1, 2); }
        });

        /* 一档/二档分量各喂多少步（点开改数值） */
        btnSetL1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { editLevelSteps(1); }
        });
        btnSetL2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { editLevelSteps(2); }
        });

        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                logBuf.setLength(0);
                tvLog.setText("暂无日志");
            }
        });
    }

    // ====================== 连接管理 ======================

    private void doConnect() {
        if (wantConnected) return;

        final String ip = etIp.getText().toString().trim();
        final String portStr = etPort.getText().toString().trim();

        if (ip.length() == 0) {
            toast("请填写服务器地址");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (Exception e) {
            toast("端口号不对");
            return;
        }
        if (port <= 0 || port > 65535) {
            toast("端口号范围 1~65535");
            return;
        }

        if (findWifiNetwork() == null) {
            new AlertDialog.Builder(this)
                    .setTitle("未检测到 WiFi")
                    .setMessage("手机现在没连任何 WiFi。\n\n请先连上热点「FishFeeder」（密码 fish1234），并关闭移动数据，再来点连接。\n\n仍然要尝试连接吗？")
                    .setPositiveButton("仍然尝试", (d, w) -> startConnect(ip, port))
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        startConnect(ip, port);
    }

    private void startConnect(final String ip, final int port) {
        wantConnected = true;
        setConnUi("正在连接…", C_WARN);
        hideKeyboard();
        connectPool.execute(new Runnable() {
            @Override public void run() { connectBlocking(ip, port); }
        });
    }

    private void connectBlocking(final String ip, final int port) {
        closeQuietly();

        Socket s = new Socket();
        try {
            /* 手机的移动数据开着时，默认路由可能走 5G，这里强制把这个 socket 绑到 WiFi 上 */
            Network wifi = findWifiNetwork();
            if (wifi != null) {
                try { wifi.bindSocket(s); } catch (Exception ignored) { }
            }
            s.connect(new InetSocketAddress(ip, port), 4000);
            s.setTcpNoDelay(true);

            socket = s;
            out = s.getOutputStream();
            connected = true;

            ui.post(() -> onConnected(ip, port));

            BufferedReader br = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                final String l = line.trim();
                if (l.length() > 0) {
                    ui.post(() -> onLine(l));
                }
            }
            ui.post(() -> {
                if (wantConnected) onRemoteClosed();
            });
        } catch (Exception e) {
            final String msg = (e.getMessage() == null || e.getMessage().length() == 0)
                    ? e.getClass().getSimpleName() : e.getMessage();
            ui.post(() -> {
                if (wantConnected) onConnectFail(msg);
            });
        }
    }

    private void disconnect() {
        wantConnected = false;
        connected = false;
        lastTimeSyncMs = 0L;
        ui.removeCallbacks(autoRefresh);
        closeQuietly();
        setConnUi("未连接", C_SUB);
        appendLog("·", "已断开连接");
    }

    private void closeQuietly() {
        connected = false;
        OutputStream o = out;
        out = null;
        if (o != null) { try { o.close(); } catch (Exception ignored) { } }
        Socket s = socket;
        socket = null;
        if (s != null) { try { s.close(); } catch (Exception ignored) { } }
    }

    private void onConnected(final String ip, final int port) {
        if (!wantConnected) {
            closeQuietly();
            return;
        }
        setConnUi("已连接 " + ip + ":" + port, C_OK);
        appendLog("·", "已连接 " + ip + ":" + port);
        /* 一连上就把手机上的北京时间写给板子，板子时间立刻正确，不再停在 08:00 */
        syncPhoneTime(false);
        toast("已按手机时间（北京时间）自动对时");
        statusLogWanted = true;
        sendRaw("STATUS", false);
        ui.removeCallbacks(autoRefresh);
        ui.postDelayed(autoRefresh, 5000);
    }

    private void onConnectFail(final String msg) {
        wantConnected = false;
        closeQuietly();
        ui.removeCallbacks(autoRefresh);
        setConnUi("连接失败", C_ERR);
        appendLog("·", "连接失败: " + msg);
        new AlertDialog.Builder(this)
                .setTitle("连接失败")
                .setMessage("原因：" + msg + "\n\n请检查：\n1. 手机是否连上热点 FishFeeder（密码 fish1234）\n2. 是否已关闭移动数据（4G/5G）\n3. 板子是否通电，上电后等 15~20 秒再试\n4. 地址是否为 192.168.4.1，端口 8086")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void onRemoteClosed() {
        wantConnected = false;
        connected = false;
        lastTimeSyncMs = 0L;
        closeQuietly();
        ui.removeCallbacks(autoRefresh);
        setConnUi("连接已断开", C_ERR);
        appendLog("·", "连接已断开（板子重启或热点断开）");
    }

    private Network findWifiNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            Network[] nets = cm.getAllNetworks();
            if (nets == null) return null;
            for (Network n : nets) {
                NetworkCapabilities cap = cm.getNetworkCapabilities(n);
                if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return n;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ====================== 指令发送 ======================

    private void sendRaw(final String cmd, final boolean silent) {
        final OutputStream o = out;
        if (!connected || o == null) {
            if (!silent) toast("还没连接，请先点「连接」");
            return;
        }
        if (!silent) appendLog("→", cmd);

        writePool.execute(new Runnable() {
            @Override public void run() {
                try {
                    o.write((cmd + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    o.flush();
                } catch (Exception e) {
                    final String m = (e.getMessage() == null || e.getMessage().length() == 0)
                            ? e.getClass().getSimpleName() : e.getMessage();
                    ui.post(() -> appendLog("·", "发送失败: " + m));
                }
            }
        });
    }

    /** 取手机当前时间，按北京时间（Asia/Shanghai）格式化 */
    private static String nowBeijing() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return f.format(new Date());
    }

    /** 把手机时间（北京时间）写给板子：TIME=YYYY-MM-DD HH:MM:SS */
    private void syncPhoneTime(boolean auto) {
        if (!connected) return;
        String ts = nowBeijing();
        lastTimeSyncMs = System.currentTimeMillis();
        appendLog("→", "对时 TIME=" + ts + (auto ? "（自动）" : ""));
        sendRaw("TIME=" + ts, true);
    }

    /** 自动投喂开关显示（本地即时更新，不等 STATUS 回包） */
    private void setAutoView(boolean on) {
        autoOn = on;
        tvAuto.setText(on ? "已开启" : "已关闭");
        tvAuto.setTextColor(on ? C_OK : C_SUB);
        btnAutoToggle.setText(on ? "自动投喂：开" : "自动投喂：关");
    }

    /** 两顿各自的分量按钮：高亮这一顿当前选的那一档 */
    private void setSlotLevelView() {
        btnS1L1.setTextColor(slot1Level == 1 ? C_OK : C_SUB);
        btnS1L2.setTextColor(slot1Level == 2 ? C_OK : C_SUB);
        btnS2L1.setTextColor(slot2Level == 1 ? C_OK : C_SUB);
        btnS2L2.setTextColor(slot2Level == 2 ? C_OK : C_SUB);
    }

    /** 两档分量步数显示（状态栏 + 设置区都更新） */
    private void setStepsView() {
        String a = level1Steps > 0 ? level1Steps + " 步" : "—";
        String b = level2Steps > 0 ? level2Steps + " 步" : "—";
        tvL1Steps.setText(a);
        tvL2Steps.setText(b);
        tvL1StepsSet.setText(a);
        tvL2StepsSet.setText(b);
    }

    /** 刷新界面上的「当前时间」：未对时时加提醒 */
    private void updateTimeView() {
        if ("—".equals(boardTimeText)) {
            tvTime.setText("—");
            return;
        }
        tvTime.setText(boardSynced ? boardTimeText : boardTimeText + "  （未对时）");
    }

    private void confirmFeed() {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("远程投喂")
                .setMessage("确定现在投喂一次吗？\n电机会转动约 30 秒，期间界面不会响应其它指令。")
                .setPositiveButton("投喂", (d, w) -> sendRaw("FEED", false))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 当前某顿的时间 [时, 分]：优先用板子回报的，其次用手机当前时间 */
    private int[] currentSlotHM(int slot) {
        String cur = (slot == 0) ? slot1Time : slot2Time;
        if (cur != null && cur.length() >= 5) {
            try {
                return new int[]{
                        Integer.parseInt(cur.substring(0, 2)),
                        Integer.parseInt(cur.substring(3, 5))};
            } catch (Exception ignored) { }
        }
        String now = nowBeijing();
        return new int[]{
                Integer.parseInt(now.substring(11, 13)),
                Integer.parseInt(now.substring(14, 16))};
    }

    private void sendSlot(int slot, int hour, int minute) {
        String hm = String.format(Locale.US, "%02d:%02d", hour, minute);
        /* 本地先显示新时间，不用等下一次投喂才更新 */
        if (slot == 0) { slot1Time = hm; slot1On = true; }
        else           { slot2Time = hm; slot2On = true; }
        updateSlotViews();
        toast((slot == 0 ? "第 1 顿" : "第 2 顿") + " 已设为 " + hm);
        sendRaw(String.format(Locale.US, "SET%d=%s", slot + 1, hm), false);
    }

    /**
     * 方式一：闹钟式上下滚动轮盘（时 0~23 / 分 0~59 两个滚轮，上下滑选数字）
     */
    private void wheelSlotTime(final int slot) {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        int[] hm = currentSlotHM(slot);
        float density = getResources().getDisplayMetrics().density;

        final NumberPicker npH = new NumberPicker(this);
        npH.setMinValue(0);
        npH.setMaxValue(23);
        npH.setValue(hm[0]);
        npH.setWrapSelectorWheel(true);
        npH.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        npH.setFormatter(new NumberPicker.Formatter() {
            @Override public String format(int value) {
                return String.format(Locale.US, "%02d", value);
            }
        });

        final NumberPicker npM = new NumberPicker(this);
        npM.setMinValue(0);
        npM.setMaxValue(59);
        npM.setValue(hm[1]);
        npM.setWrapSelectorWheel(true);
        npM.setDescendantFocusability(NumberPicker.FOCUS_BLOCK_DESCENDANTS);
        npM.setFormatter(new NumberPicker.Formatter() {
            @Override public String format(int value) {
                return String.format(Locale.US, "%02d", value);
            }
        });

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        int pad = (int) (20 * density);
        row.setPadding(pad, pad / 2, pad, pad / 2);

        row.addView(npH, new LinearLayout.LayoutParams(0, (int) (170 * density), 1f));

        TextView tvH = new TextView(this);
        tvH.setText("时");
        tvH.setTextSize(15);
        row.addView(tvH);

        row.addView(npM, new LinearLayout.LayoutParams(0, (int) (170 * density), 1f));

        TextView tvM = new TextView(this);
        tvM.setText("分");
        tvM.setTextSize(15);
        row.addView(tvM);

        new AlertDialog.Builder(this)
                .setTitle(slot == 0 ? "第 1 顿投喂时间（滚轮选择）" : "第 2 顿投喂时间（滚轮选择）")
                .setView(row)
                .setPositiveButton("确定", (d, w) -> sendSlot(slot, npH.getValue(), npM.getValue()))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 给某一顿选分量档位：slot 0=第1顿 1=第2顿；level 1=一档 2=二档 */
    private void sendSlotLevel(int slot, int level) {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        if (slot == 0) slot1Level = level; else slot2Level = level;
        setSlotLevelView();                     /* 本地先高亮，不用等回包 */
        toast((slot == 0 ? "第 1 顿" : "第 2 顿") + " 已选"
                + (level == 1 ? "一档（小份）" : "二档（大份）"));
        sendRaw("SL" + (slot + 1) + "=" + level, false);
    }

    /** 改某一档分量各喂多少步（弹输入框，1000~20000） */
    private void editLevelSteps(final int level) {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setFilters(new InputFilter[]{ new InputFilter.LengthFilter(5) });
        et.setSingleLine(true);
        et.setGravity(android.view.Gravity.CENTER);
        int cur = (level == 1) ? level1Steps : level2Steps;
        et.setText(cur > 0 ? String.valueOf(cur) : "");

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(level == 1 ? "一档分量（小份）步数" : "二档分量（大份）步数")
                .setView(et)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> {
            et.requestFocus();
            et.setSelection(et.getText().length());
            dlg.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                int val;
                try {
                    val = Integer.parseInt(et.getText().toString().trim());
                } catch (Exception e) {
                    toast("请输入数字");
                    return;
                }
                if (val < 1000 || val > 20000) {
                    toast("步数范围 1000~20000（再大电机空转太久）");
                    return;
                }
                if (level == 1) level1Steps = val; else level2Steps = val;
                setStepsView();                 /* 立刻显示新值 */
                toast((level == 1 ? "一档" : "二档") + "分量已设为 " + val + " 步");
                sendRaw("L" + level + "=" + val, false);
                dlg.dismiss();
            });
        });
        dlg.show();
    }

    // ====================== 接收与解析 ======================

    private void onLine(final String line) {
        if (line.startsWith("STATUS ")) {
            parseStatus(line);
            if (statusLogWanted) {
                appendLog("←", line);
                statusLogWanted = false;
            }
        } else if (line.startsWith("EVENT STEPS=")) {
            /* 板上按 K3（一档）/ K4（二档）选分量后，板子发来的实时反馈 */
            appendLog("←", line);
            String steps = findGroup(P_STEPS, line);
            if (steps != null) {
                String src = line.contains("SRC=KEY2") ? "板上 K2：一档（小份）"
                           : line.contains("SRC=KEY4") ? "板上 K4：二档（大份）" : "板上选分量";
                toast(src + " → " + steps + " 步");
            }
        } else if (line.startsWith("EVENT TIME=")) {
            /* 对时事件（保留兼容）：手机/板子改时间后的实时反馈 */
            appendLog("←", line);
            Matcher m = P_EVENT_TIME.matcher(line);
            if (m.find()) {
                boardTimeText = m.group(1);
                boardSynced = true;
                updateTimeView();
                toast("时间已更新 → " + boardTimeText.substring(11));
            }
        } else if (line.startsWith("EVENT AUTO=")) {
            /* 板子上按 K2 开/关自动投喂，手机端同步显示 */
            appendLog("←", line);
            String auto = findGroup(P_AUTO, line);
            if (auto != null) {
                boolean on = "ON".equals(auto);
                setAutoView(on);
                toast("板上按键：自动投喂" + (on ? "已开启" : "已关闭"));
            }
        } else if (line.startsWith("OK SL1=") || line.startsWith("OK SL2=")) {
            /* 板子确认某顿选档：同步高亮 */
            appendLog("←", line);
            String s1 = findGroup(P_SL1, line);
            String s2 = findGroup(P_SL2, line);
            if (line.startsWith("OK SL1=") && s1 != null) slot1Level = Integer.parseInt(s1);
            if (line.startsWith("OK SL2=") && s2 != null) slot2Level = Integer.parseInt(s2);
            setSlotLevelView();
        } else if (line.startsWith("OK L1=") || line.startsWith("OK L2=")) {
            /* 板子确认某一档步数：同步显示 */
            appendLog("←", line);
            String a = findGroup(P_L1, line);
            String b = findGroup(P_L2, line);
            if (a != null && line.startsWith("OK L1=")) level1Steps = Integer.parseInt(a);
            if (b != null && line.startsWith("OK L2=")) level2Steps = Integer.parseInt(b);
            setStepsView();
        } else if (line.startsWith("OK AUTO=")) {
            /* 板子确认自动投喂开关：立刻同步显示 */
            appendLog("←", line);
            String auto = findGroup(P_AUTO, line);
            if (auto != null) setAutoView("ON".equals(auto));
        } else if (line.startsWith("OK SET1=") || line.startsWith("OK SET2=")) {
            /* 设置投喂时间成功：马上刷一次状态，让「第 1 顿 / 第 2 顿」立刻更新 */
            appendLog("←", line);
            sendRaw("STATUS", true);
        } else if (line.startsWith("OK TIME=")) {
            /* 对时成功的回复：立刻更新当前时间 */
            appendLog("←", line);
            Matcher m = P_TIME.matcher(line);
            if (m.find()) {
                boardTimeText = m.group(1);
                boardSynced = true;
                updateTimeView();
            }
        } else {
            appendLog("←", line);
            if (line.startsWith("EVENT FEED_DONE")) {
                toast("投喂完成");
            } else if (line.startsWith("ERR ")) {
                toast(line);
            }
        }
    }

    private void parseStatus(String line) {
        Matcher m;

        m = P_TIME.matcher(line);
        if (m.find()) boardTimeText = m.group(1);

        String sync = findGroup(P_SYNC, line);
        if (sync != null) boardSynced = "1".equals(sync);
        updateTimeView();

        String next = findGroup(P_NEXT, line);
        String nextday = findGroup(P_NEXTDAY, line);
        if (next != null) {
            if ("NONE".equals(next)) {
                tvNext.setText("未设置");
            } else {
                String suffix = "TOMORROW".equals(nextday) ? "（明天）" : "";
                tvNext.setText(next + suffix);
            }
        }

        String auto = findGroup(P_AUTO, line);
        if (auto != null) setAutoView("ON".equals(auto));

        /* 两顿各自选的分量档位 */
        String sl1 = findGroup(P_SL1, line);
        String sl2 = findGroup(P_SL2, line);
        if (sl1 != null) slot1Level = Integer.parseInt(sl1);
        if (sl2 != null) slot2Level = Integer.parseInt(sl2);
        setSlotLevelView();

        /* 一档/二档各多少步 */
        String l1 = findGroup(P_L1, line);
        String l2 = findGroup(P_L2, line);
        if (l1 != null) level1Steps = Integer.parseInt(l1);
        if (l2 != null) level2Steps = Integer.parseInt(l2);
        setStepsView();

        boolean slotChanged = false;
        Matcher s1 = P_SLOT1.matcher(line);
        if (s1.find()) {
            slot1Time = s1.group(1);
            slot1On = "ON".equals(s1.group(2));
            slotChanged = true;
        }
        Matcher s2 = P_SLOT2.matcher(line);
        if (s2.find()) {
            slot2Time = s2.group(1);
            slot2On = "ON".equals(s2.group(2));
            slotChanged = true;
        }
        if (slotChanged) {
            updateSlotViews();
        }

        String count = findGroup(P_COUNT, line);
        if (count != null) tvCount.setText(count + " 次");

        String clients = findGroup(P_CLIENTS, line);
        if (clients != null) tvClients.setText(clients + " 台");
    }

    /** 刷新状态面板 + 设置区里的两顿时间 */
    private void updateSlotViews() {
        String s1 = slot1Time == null ? "—" : slot1Time + (slot1On ? "（开）" : "（关）");
        String s2 = slot2Time == null ? "—" : slot2Time + (slot2On ? "（开）" : "（关）");
        tvSlot1.setText(s1);
        tvSlot2.setText(s2);
        tvSlot1Time.setText(slot1Time == null ? "—" : slot1Time);
        tvSlot2Time.setText(slot2Time == null ? "—" : slot2Time);
    }

    private static String findGroup(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group(1) : null;
    }

    // ====================== 界面辅助 ======================

    private void setConnUi(String text, int color) {
        tvConnState.setText(text);
        tvConnState.setTextColor(color);
        btnConnect.setText(wantConnected ? "断开" : "连接");
    }

    private void appendLog(String tag, String msg) {
        String ts = timeFmt.format(new Date());
        logBuf.append("[").append(ts).append("] ").append(tag).append(" ").append(msg).append("\n");
        if (logBuf.length() > 12000) {
            logBuf.delete(0, logBuf.length() - 8000);
        }
        tvLog.setText(logBuf.toString());
        svLog.post(new Runnable() {
            @Override public void run() { svLog.fullScroll(View.FOCUS_DOWN); }
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        View v = getCurrentFocus();
        if (imm != null && v != null) {
            imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        }
    }

    /** 把整棵界面里的 Button 都设成不可聚焦（只影响焦点，不影响点击） */
    private static void disableButtonFocus(View v) {
        if (v instanceof Button) {
            v.setFocusable(false);
            v.setFocusableInTouchMode(false);
        } else if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                disableButtonFocus(g.getChildAt(i));
            }
        }
    }

    @Override
    protected void onDestroy() {
        wantConnected = false;
        ui.removeCallbacks(autoRefresh);
        closeQuietly();
        connectPool.shutdownNow();
        writePool.shutdownNow();
        super.onDestroy();
    }
}
