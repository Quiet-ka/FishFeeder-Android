package com.fishfeeder.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.TimePicker;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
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

    private EditText etIp, etPort, etSteps;
    private Button btnConnect, btnRefresh, btnFeed, btnAutoOn, btnAutoOff, btnWifi, btnHelp;
    private Button btnSetTime, btnSet1, btnSet2, btnSetSteps, btnClear;
    private TextView tvConnState, tvTime, tvNext, tvAuto, tvCount, tvSteps, tvClients, tvLog;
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

    private static final Pattern P_TIME = Pattern.compile("TIME=(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})");
    private static final Pattern P_EVENT_TIME = Pattern.compile("EVENT TIME=(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})");
    private static final Pattern P_NEXT = Pattern.compile("NEXT=(\\S+)");
    private static final Pattern P_NEXTDAY = Pattern.compile("NEXTDAY=(\\S+)");
    private static final Pattern P_AUTO = Pattern.compile("AUTO=(\\S+)");
    private static final Pattern P_SYNC = Pattern.compile("SYNC=(\\d)");
    private static final Pattern P_STEPS = Pattern.compile("STEPS=(\\d+)");
    private static final Pattern P_COUNT = Pattern.compile("COUNT=(\\d+)");
    private static final Pattern P_CLIENTS = Pattern.compile("CLIENTS=(\\d+)");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etIp = (EditText) findViewById(R.id.etIp);
        etPort = (EditText) findViewById(R.id.etPort);
        etSteps = (EditText) findViewById(R.id.etSteps);

        btnConnect = (Button) findViewById(R.id.btnConnect);
        btnRefresh = (Button) findViewById(R.id.btnRefresh);
        btnFeed = (Button) findViewById(R.id.btnFeed);
        btnAutoOn = (Button) findViewById(R.id.btnAutoOn);
        btnAutoOff = (Button) findViewById(R.id.btnAutoOff);
        btnWifi = (Button) findViewById(R.id.btnWifi);
        btnHelp = (Button) findViewById(R.id.btnHelp);
        btnSetTime = (Button) findViewById(R.id.btnSetTime);
        btnSet1 = (Button) findViewById(R.id.btnSet1);
        btnSet2 = (Button) findViewById(R.id.btnSet2);
        btnSetSteps = (Button) findViewById(R.id.btnSetSteps);
        btnClear = (Button) findViewById(R.id.btnClear);

        tvConnState = (TextView) findViewById(R.id.tvConnState);
        tvTime = (TextView) findViewById(R.id.tvTime);
        tvNext = (TextView) findViewById(R.id.tvNext);
        tvAuto = (TextView) findViewById(R.id.tvAuto);
        tvCount = (TextView) findViewById(R.id.tvCount);
        tvSteps = (TextView) findViewById(R.id.tvSteps);
        tvClients = (TextView) findViewById(R.id.tvClients);
        tvLog = (TextView) findViewById(R.id.tvLog);
        svLog = (ScrollView) findViewById(R.id.svLog);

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

        btnAutoOn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("AUTO=ON", false); }
        });

        btnAutoOff.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("AUTO=OFF", false); }
        });

        btnWifi.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("WIFI?", false); }
        });

        btnHelp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendRaw("HELP", false); }
        });

        btnSetTime.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { manualSyncTime(); }
        });

        btnSet1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickTime(0); }
        });

        btnSet2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickTime(1); }
        });

        btnSetSteps.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { sendSteps(); }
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

    /** 手动点「立即同步」：立刻对时并给提示 */
    private void manualSyncTime() {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        syncPhoneTime(false);
        toast("已按手机时间（北京时间）对时");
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

    /** mode: 0=SET1, 1=SET2, 2=校准时间 */
    private void pickTime(final int mode) {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        Calendar cal = Calendar.getInstance();
        TimePickerDialog dlg = new TimePickerDialog(this,
                new TimePickerDialog.OnTimeSetListener() {
                    @Override public void onTimeSet(TimePicker view, int hourOfDay, int minute) {
                        if (mode == 2) {
                            int sec = Calendar.getInstance().get(Calendar.SECOND);
                            sendRaw(String.format(Locale.US, "TIME=%02d:%02d:%02d", hourOfDay, minute, sec), false);
                        } else {
                            sendRaw(String.format(Locale.US, "SET%d=%02d:%02d", mode + 1, hourOfDay, minute), false);
                        }
                    }
                },
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true);
        dlg.show();
    }

    private void sendSteps() {
        if (!connected) {
            toast("还没连接，请先点「连接」");
            return;
        }
        etSteps.setInputType(InputType.TYPE_CLASS_NUMBER);
        String s = etSteps.getText().toString().trim();
        int v;
        try {
            v = Integer.parseInt(s);
        } catch (Exception e) {
            toast("请输入数字");
            return;
        }
        if (v < 1000 || v > 60000) {
            toast("步数范围 1000~60000");
            return;
        }
        sendRaw("STEPS=" + v, false);
    }

    // ====================== 接收与解析 ======================

    private void onLine(final String line) {
        if (line.startsWith("STATUS ")) {
            parseStatus(line);
            if (statusLogWanted) {
                appendLog("←", line);
                statusLogWanted = false;
            }
        } else if (line.startsWith("EVENT TIME=")) {
            /* 板子上按 K3（小时+1）/ K4（分钟+1）后，板子发来的实时反馈 */
            appendLog("←", line);
            Matcher m = P_EVENT_TIME.matcher(line);
            if (m.find()) {
                boardTimeText = m.group(1);
                updateTimeView();
                String src;
                if (line.contains("SRC=KEY3")) src = "板上按键 小时+1";
                else if (line.contains("SRC=KEY4")) src = "板上按键 分钟+1";
                else src = "板上调时";
                toast(src + " → " + boardTimeText.substring(11));
            }
        } else if (line.startsWith("EVENT AUTO=")) {
            /* 板子上按 K2 开/关自动投喂，手机端同步显示 */
            appendLog("←", line);
            String auto = findGroup(P_AUTO, line);
            if (auto != null) {
                boolean on = "ON".equals(auto);
                tvAuto.setText(on ? "已开启" : "已关闭");
                tvAuto.setTextColor(on ? C_OK : C_SUB);
                toast("板上按键：自动投喂" + (on ? "已开启" : "已关闭"));
            }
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
        if (auto != null) {
            tvAuto.setText("ON".equals(auto) ? "已开启" : "已关闭");
            tvAuto.setTextColor("ON".equals(auto) ? C_OK : C_SUB);
        }

        String steps = findGroup(P_STEPS, line);
        if (steps != null) tvSteps.setText(steps + " 步");

        String count = findGroup(P_COUNT, line);
        if (count != null) tvCount.setText(count + " 次");

        String clients = findGroup(P_CLIENTS, line);
        if (clients != null) tvClients.setText(clients + " 台");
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
