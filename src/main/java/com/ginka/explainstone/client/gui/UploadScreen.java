package com.ginka.explainstone.client.gui;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.client.ClientRefresh;
import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.client.DeletedMirror;
import com.ginka.explainstone.client.Links;
import com.ginka.explainstone.client.LocalMusicIndex;
import com.ginka.explainstone.client.OpenFolder;
import com.ginka.explainstone.client.TrackLibrary;
import com.ginka.explainstone.client.UploadBatch;
import com.ginka.explainstone.client.UploadNotice;
import com.ginka.explainstone.client.Uploader;
import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.logic.LocalFile;
import com.ginka.explainstone.logic.LocalTrackStatus;
import com.ginka.explainstone.media.Codec;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * **上传界面**：本机 {@code music/} 里每一首的去向，一行一个状态。
 *
 * <p>八个状态（判定全在 {@link LocalTrackStatus}，这里只画）：
 * <b>已上传</b>（服务端目录里已有这个名字）/ <b>上传中</b> / <b>重传中</b> / <b>等待上传</b> /
 * <b>不可上传</b>（附原因）/ <b>需改名</b>（同内容异名 / 同名异内容）/ <b>可上传</b>。
 * 点「可上传」那一行就开始传，**可以连着点多首**，其余进队列；**除它以外一律不发包**，只在状态行说原因。
 *
 * <p>投放口的行之后还接一段 {@code rejected/} 里的文件（第八态 <b>已拒收</b>）：被挪出去的
 * 失败品**本该有下落**——否则玩家拖进去一份 mp3、两秒后它自己消失，界面上什么都不留。它们排在
 * 最后、不可点、不参与「全部上传」，点一下只说清"为什么在这儿、原件在哪"；多人服上本机没有
 * 这一格，那一段自然为空。
 *
 * <p><b>「已上传」在界面上是禁止项</b>：这一行点了不会重传，也不会发出任何包。判定看服务端目录
 * （服务端权威），所以**目录还没到的那一瞬也不许点**——那时候每行都只能算"不知道"，
 * 放行等于让刚传完的歌被再传一遍。两道闸：目录未知 → 一律不传；目录已知但这一首已在
 * 目录里 → 也不传（防止 10 tick 的刷新间隔里点中刚传完的那一行）。
 *
 * <p><b>版式</b>：入口是主界面的「新增音频文件」，与主界面共用同一套左栏（{@link Sidebar}）——
 * 刷新 / 全部上传 / 打开文件夹 / 重新扫描本地歌曲 / 打开格式转换网站；返回只剩 ESC。
 * 左栏按钮用原版尺寸（20px 高、9px 字，与 Esc 菜单同大），顶部提示的上沿与左栏第一格对齐；
 * 右侧内容区（提示、进度、列表、状态行）的字号与左栏一致。
 *
 * <p>顶部什么都不写：列表上沿与左栏第一格（「全局同步」）**同一条线**。进度 / 排队那一句画在
 * **列表下方、状态行上方**——它说的是"正在发生什么"，和底部那些话归在一起；只在真有任务时
 * 占位，没任务时列表不会平白短一行。
 */
@SideOnly(Side.CLIENT)
public class UploadScreen extends GuiScreen {

    private static final int BTN_REFRESH = 1;
    private static final int BTN_UPLOAD_ALL = 2;
    private static final int BTN_OPEN_FOLDER = 3;
    private static final int BTN_RESCAN = 4;
    private static final int BTN_CONVERT_SITE = 5;

    private static final int ROW_H = Layout.ROW_H;
    private static final int LINE_H = Layout.LINE_H;
    private static final int REFRESH_TICKS = 10;
    /**
     * 低于这个尺寸就不再排版，只画一句「窗口太小」。
     *
     * <p>"一行放不下折行"只解决了横向：GUI 窄下去时折出来的行**更多**，高度又不够，于是提示
     * 直接画到标题与按钮上（实测 227×105 整页叠字）。这里的口径是**停止显示**，不是继续挤：
     * 左栏排不完、或进度 + 至少一行列表 + 状态行装不下，就只留一句提示。
     *
     * <p>标题竖排到最左边，左栏整体让出 {@link Layout#TITLE_W} 一列，左栏宽 98：两侧留白各 6、
     * 右侧内容区至少留 97 → 6 + 12 + 98 + 6 + 97 + 6 = 225。
     * 下限高度 160 是实测过的边界（左栏下边界 128，离 {@code height-PAD} 还远；
     * 再低连一行列表加状态行都放不下）。
     */
    private static final int MIN_W = 225;
    private static final int MIN_H = 160;

    private final SpeakerScreen parent;
    private final BlockPos pos;
    private Sidebar sidebar;
    private final List<LocalTrackStatus.Row> rows = new ArrayList<LocalTrackStatus.Row>();
    /**
     * 名字 → 编码：**来自后台索引的快照**（{@link LocalMusicIndex}），这里只用来画「· Opus」。
     *
     * <p>页头读取与编码缓存都在索引线程里做，这一页不碰磁盘。
     */
    private final Map<String, Codec> codecs = new HashMap<String, Codec>();
    private final Set<String> failed = new HashSet<String>();
    private int scroll;
    private String status;
    /** 当前这行状态是"失败/被拒"的原因（画成红色），还是普通说明（灰）。 */
    private boolean statusFailed;
    /** 已经取过的 {@link UploadNotice#sequence()}：变了才换状态行，不必每帧比字符串。 */
    private int seenNotice;
    private long nextRefresh;
    private String lastUploading;
    private boolean wasBusy;
    /**
     * 折行结果的缓存：键是"内容区宽度 + 原文"。
     *
     * <p>为什么要缓存：{@link #statusLines()} 在 {@link #fits()}、{@link #mouseClicked} 里都会被调到，
     * 每帧也会被列一遍，每次重新折纯属浪费；而宽度或语言一变（键变了）就必须重算——切中英文时
     * 同一条文案的宽度差很多，拿旧行数去排版会把列表上沿算错。
     */
    private String statusKey;
    private List<String> statusLines = Collections.emptyList();

    public UploadScreen(SpeakerScreen parent, BlockPos pos) {
        this.parent = parent;
        this.pos = pos;
    }

    @Override
    public void initGui() {
        buttonList.clear();
        sidebar = new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(BTN_REFRESH, GuiText.format("gui.explainstone.sidebar.refresh"))
            .divider()
            .button(BTN_UPLOAD_ALL, GuiText.format("gui.explainstone.upload.all"))
            .divider()
            .button(BTN_OPEN_FOLDER, GuiText.format("gui.explainstone.sidebar.open_folder"))
            .button(BTN_RESCAN, GuiText.format("gui.explainstone.sidebar.rescan"))
            .button(BTN_CONVERT_SITE, GuiText.format("gui.explainstone.sidebar.convert_site"));
        if (!fits()) {
            // 太小：连按钮都不放。看不见却点得到，比"不显示"更像坏了
            return;
        }
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (slot.isButton()) {
                // 原版 GuiButton：按钮高 20、9px 字，与 Esc 菜单的按钮同大；尺寸由 Sidebar 给
                buttonList.add(new GuiButton(slot.id, slot.x, slot.y, slot.w, slot.h, slot.label));
            }
        }
        LocalMusicIndex.requestRefresh();
        // 打开这一页就先把删除账本要一份：上传前的第一道比对要用它，
        // 而服务端那份 10 秒才推一次（进服时给过一份，可能已经旧了）
        DeletedMirror.request(false);
        rebuildRows();
        // 进页面先看信箱：上一次的失败原因可能就是玩家点进来要找的东西
        applyNoticeIfAny();
    }

    /**
     * 当前尺寸放得下吗（见 {@link #MIN_W} 的说明）。
     *
     * <p>除了固定下限，还要求列表至少排得下一行：底部状态行折成多行时向上长，
     * 长到把列表整个吃掉就该停手。
     */
    private boolean fits() {
        return Layout.fits(width, height, MIN_W, MIN_H,
            sidebar == null ? 0 : sidebar.bottom(), 0, statusRows())
            && listBottom() - listTop() >= ROW_H;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    /** Esc / 关闭都回主界面（不是回到游戏）。 */
    @Override
    public void onGuiClosed() {
        if (parent != null) {
            parent.onUploadScreenClosed();
        }
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        switch (button.id) {
            case BTN_REFRESH:
                // 与主界面同一个动作：重扫本地 + 重取目录与账本（见 ClientRefresh）
                ClientRefresh.forceAll();
                LocalMusicIndex.requestRefresh();
                nextRefresh = 0L;
                rebuildRows();
                setStatus(GuiText.format("gui.explainstone.sidebar.refreshing"));
                break;
            case BTN_UPLOAD_ALL:
                uploadAll();
                break;
            case BTN_OPEN_FOLDER:
                openFolder();
                break;
            case BTN_RESCAN:
                rescan();
                break;
            case BTN_CONVERT_SITE:
                openConverter();
                break;
            default:
                break;
        }
    }

    /**
     * 「全部上传」：所有「可上传」的行一次交给通道。
     *
     * <p>循环与"数得清几首进了队"都在 {@link UploadBatch}（界面不碰上传队列），这里只把结果
     * 写成一句话——**说清几首没进去**，而不是只报"已全部上传"。
     */
    private void uploadAll() {
        if (!ClientCatalog.isKnown()) {
            setStatus(GuiText.format("gui.explainstone.upload.catalog_pending"));
            return;
        }
        File dir = ClientSetup.musicDir();
        UploadBatch.Result result = UploadBatch.uploadAll(dir, rows);
        if (result.ready == 0) {
            setStatus(result.needRename > 0
                ? GuiText.format("gui.explainstone.upload.all_need_rename",
                    String.valueOf(result.needRename))
                : GuiText.format("gui.explainstone.upload.all_nothing"));
        } else if (result.refused == 0) {
            setStatus(result.needRename > 0
                ? GuiText.format("gui.explainstone.upload.all_started_need_rename",
                    String.valueOf(result.queued), String.valueOf(result.needRename))
                : GuiText.format("gui.explainstone.upload.all_started",
                    String.valueOf(result.queued)));
        } else {
            setStatus(GuiText.format("gui.explainstone.upload.all_partly",
                String.valueOf(result.queued), String.valueOf(result.refused)));
        }
        // **别让"清场"把总结吃掉**：每一次 startQuiet 都会先 UploadNotice.clear()，
        // 下一帧 applyNoticeIfAny 看到序号变了就会把状态行换成"没有话"。这里把序号记成当前值，
        // 之后的真提示（异步失败）序号会更大，照旧能顶上来。
        seenNotice = UploadNotice.sequence();
        // 立刻重排一次：这些行应当马上变成「上传中 / 等待上传」，而不是等下一次 0.5 秒的刷新
        rebuildRows();
    }

    /**
     * 「打开文件夹」：调起系统文件管理器，直接停在 {@code config/explainstone/music}。
     *
     * <p>**界面不关**：玩家拖完文件回来，按「重新扫描本地歌曲」（或等索引自己按 mtime 重扫）。
     */
    private void openFolder() {
        File dir = ClientSetup.musicDir();
        if (OpenFolder.open(dir)) {
            TrackLibrary.rescan();
            LocalMusicIndex.requestRefresh();
            setStatus(GuiText.format("gui.explainstone.upload.folder_opened"));
        } else {
            setStatus(GuiText.format("gui.explainstone.simple.local_failed",
                dir == null ? "?" : dir.getAbsolutePath()));
        }
    }

    /**
     * 「重新扫描本地歌曲」：重扫在后台跑，这里立刻按手上这份快照重排一次，结果到了下一 tick 换掉。
     *
     * <p>顺手要一份最新的删除账本（「重扫完就要传」是常态，不等服务端那 10 秒）。
     */
    private void rescan() {
        LocalMusicIndex.requestRefresh();
        DeletedMirror.request(true);
        rebuildRows();
        // 只数投放口那几份：拒收区的行也算进来的话，"重新扫描完成：8 个文件"里会有几个
        // 根本不在 music/ 里，玩家拿这个数去对文件夹会对不上
        setStatus(GuiText.format("gui.explainstone.upload.rescanned",
            String.valueOf(LocalMusicIndex.entries().size())));
    }

    /** 「打开格式转换网站」：系统浏览器打开 {@link Links#FORMAT_CONVERTER}（动作在 Links，界面不碰进程）。 */
    private void openConverter() {
        if (Links.open(Links.FORMAT_CONVERTER)) {
            setStatus(GuiText.format("gui.explainstone.upload.site_opened"));
        } else {
            setStatus(GuiText.format("gui.explainstone.upload.site_failed", Links.FORMAT_CONVERTER));
        }
    }

    /**
     * 按后台索引的最新快照重排列表（**不落盘**）。
     *
     * <p>目录扫描与编码判定在 {@link LocalMusicIndex} 的线程里做；这里只是把快照拼成八态行，
     * 几十行也只是一次内存遍历。所以 0.5 秒重建一次不再有任何系统调用。
     *
     * <p>拒收区那几行接在最后（见 {@link LocalTrackStatus#withRejected}）：它们只是"下落说明"，
     * 与"能传哪几首"不混排。
     */
    private void rebuildRows() {
        List<LocalFile> entries = LocalMusicIndex.entries();
        codecs.clear();
        for (LocalFile entry : entries) {
            codecs.put(entry.name(), entry.codec());
        }
        rows.clear();
        // 当前作用域的关系结论（只读快照）：need_rename 用来把冲突行标成「需改名」，
        // 否则同名异内容会被目录命中误判成「已上传」、同内容异名会显示「可上传」
        Map<String, LocalAudioIndex.Relation> relations =
            new HashMap<String, LocalAudioIndex.Relation>();
        for (LocalFile entry : entries) {
            LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf(entry.name());
            if (relation != null) {
                relations.put(entry.name(), relation);
            }
        }
        // 用**服务端报过的**单文件上限：投放口总上限可能小于 32 MiB，
        // 拿常量判会让这些文件显示「可上传」，点下去才被拒
        long limit = Uploader.singleFileLimit();
        rows.addAll(LocalTrackStatus.withRejected(LocalTrackStatus.build(entries,
            ClientCatalog.isKnown() ? new HashSet<String>(ClientCatalog.names()) : null,
            // 「上传中」只给**真的在发片**的那首；算哈希 / 等确认时报 null，
            // 让这一行走 pendingNames 里的「等待上传」
            Uploader.uploadingName(), Uploader.pendingNames(), failed,
            limit, relations), LocalMusicIndex.rejected(), limit));
        scroll = RowList.clampScroll(scroll, rows.size(), visibleRows());
    }

    /**
     * 列表上沿：与左栏第一格（「全局同步」）**同一条线**。
     *
     * <p>背景框画在 {@code listTop - 1}，让这一行（{@link Layout#ROW_TOP}）之后框的上边正好落在
     * {@link Layout#contentTop()} 上，与按钮的上边缘齐平——与主界面同一条口径。
     *
     * <p>列表从内容区顶边开始，顶部不放进度那行（它在列表下方，见 {@link #statusRows()}）。
     */
    private int listTop() {
        return Layout.contentTop() + Layout.ROW_TOP;
    }

    /**
     * 列表下沿：这一页底部只有"进度 / 排队一句 + 状态行"（左栏也没有输入框），所以按右侧内容区
     * 的口径算；这些字折成多行时**整体向上长**，列表再让出对应的行数。
     */
    private int listBottom() {
        return Layout.listBottom(height, statusRows());
    }

    /**
     * 列表下方要画几行字：状态行折出来的行数，加上"有任务时"那一句进度 / 排队。
     *
     * <p>传给 {@link Layout#listBottom} 与 {@link Layout#rowsBottomFrom}，列表就会自动让出这些行，
     * 与主界面"状态行折行时列表跟着让"同一条口径。
     *
     * <p>**只数真的会画出来的行**：没任务时不留空位——底部平白空一行，画出来就是一条只有底色的
     * 横带。
     */
    private int statusRows() {
        return statusLines().size() + (hasProgress() ? 1 : 0);
    }

    /** 有没有要说的进度 / 排队（只判有无，正文见 {@link #progressLine()}）。 */
    private boolean hasProgress() {
        return Uploader.uploadingName() != null || Uploader.queuedCount() > 0;
    }

    /**
     * 进度 / 排队那一句（不在绘制流里也可以调，只读内存状态）。
     *
     * <p>它在**列表下方**：这一句说的是"正在发生什么"，和底部状态行是一类话；
     * 放在顶部则要占掉列表整整一行，还会让列表比左栏低一截。
     */
    private String progressLine() {
        String uploadingName = Uploader.uploadingName();
        int queuedCount = Uploader.queuedCount();
        if (uploadingName != null) {
            int percent = Uploader.progressPercent();
            String line = percent >= 0
                ? GuiText.format("gui.explainstone.upload.progress", uploadingName, String.valueOf(percent))
                : GuiText.format("gui.explainstone.upload.progress_unknown", uploadingName);
            // 队列只报数量、不点名：点名会把这一行撑长、还得轮换，而玩家要知道的是"还剩几首"。
            // 排着的是哪几首，列表里那几行「等待上传」已经写着名字了。
            if (queuedCount > 0) {
                line = line + GuiText.format("gui.explainstone.upload.queue_suffix",
                    String.valueOf(queuedCount));
            }
            return TextWrap.ellipsize(line, contentWidth(), measure());
        }
        if (queuedCount > 0) {
            return TextWrap.ellipsize(
                GuiText.format("gui.explainstone.upload.queued_line_n", String.valueOf(queuedCount)),
                contentWidth(), measure());
        }
        return null;
    }

    /**
     * 列表背景框与命中范围的下边界：最后一行网格的底边（见 {@link Layout#rowsBottomFrom}）。
     *
     * <p>与主界面同一条口径：{@link #listBottom()} 只是"列表还能长到哪"，它与行高除不尽，
     * 差值画出来就是底部那条只有底色的空行。起点由 {@link #listTop()} 给（与主界面
     * 同一条线），行数由 {@link #statusRows()} 给（含列表下方那一句进度）。
     */
    private int listRowsBottom() {
        return Layout.rowsBottomFrom(listTop(), height, statusRows());
    }

    private int contentLeft() {
        return Layout.contentLeft();
    }

    private int contentWidth() {
        return Layout.contentWidth(width);
    }

    private TextWrap.Measure measure() {
        return new TextWrap.Measure() {
            @Override
            public int of(String text) {
                return fontRenderer == null ? text.length() * 6 : fontRenderer.getStringWidth(text);
            }
        };
    }

    /** 底部状态行：按内容区宽度折行，宽度或文案变了就重算（状态随时在变，所以键里两者都有）。 */
    private List<String> statusLines() {
        String text = status != null ? status : GuiText.format("gui.explainstone.upload.idle");
        String key = width + "|" + text;
        if (!key.equals(statusKey)) {
            statusKey = key;
            statusLines = TextWrap.wrap(text, Math.max(20, contentWidth()), measure());
        }
        return statusLines;
    }

    private int visibleRows() {
        return Math.max(1, (listBottom() - listTop()) / ROW_H);
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        applyNoticeIfAny();
        if (!fits()) {
            return;
        }
        // 上一次传完（不论成败）就把名字记进"失败过"，下次再传显示「重传中」。
        // 这里看的是 currentName（通道里占着位置的那首，**从算哈希起**就有名字）而不是
        // uploadingName：后者只在发片阶段非空，服务端在受理前就拒掉（重名 / 配额 / 超限）
        // 的失败永远到不了那里，会被漏记。
        String active = Uploader.currentName();
        if (wasBusy && active == null && lastUploading != null) {
            failed.add(lastUploading);
        }
        wasBusy = active != null;
        lastUploading = active;

        long now = mc.world == null ? 0L : mc.world.getTotalWorldTime();
        if (now >= nextRefresh) {
            nextRefresh = now + REFRESH_TICKS;
            LocalMusicIndex.requestRefresh();
            rebuildRows();
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        // 下界用 >=：rowsBottom 是"最后一行之后"的那条线，落在线上不属于任何一行
        if (!fits() || mouseButton != 0 || mouseY < listTop() || mouseY >= listRowsBottom()) {
            return;
        }
        if (mouseX < contentLeft() || mouseX > contentLeft() + contentWidth()) {
            return;
        }
        int index = RowList.indexAt(mouseY, listTop(), scroll, rows.size());
        if (index < 0 || index >= rows.size()) {
            return;
        }
        LocalTrackStatus.Row row = rows.get(index);
        if (!row.actionable()) {
            explain(row);
            return;
        }
        // 目录还没到：不知道服务端有没有这一首，放行就可能把「已上传」再传一遍
        if (!ClientCatalog.isKnown()) {
            setStatus(GuiText.format("gui.explainstone.upload.catalog_pending"));
            return;
        }
        // 目录已知但这一首已经在里面（行是 10 tick 前建的）：同样不发包
        if (ClientCatalog.contains(row.name)) {
            setStatus(GuiText.format("gui.explainstone.upload.already", row.name));
            LocalMusicIndex.requestRefresh();
            rebuildRows();
            return;
        }
        File dir = ClientSetup.musicDir();
        File file = dir == null ? null : new File(dir, row.name);
        // 点上传 = "现在就要判"：要一份最新账本（服务端那份 10 秒才推一次）
        DeletedMirror.request(true);
        Uploader.startQuiet(file, row.name);
        failed.remove(row.name);
        // 立刻重排一次：这一行应当马上变成「上传中 / 等待上传」，而不是等下一次 0.5 秒的刷新。
        // 状态行**不再写"开始上传：X"**——顶部进度行已经写着是哪个文件，两行说的是同一件事
        rebuildRows();
    }

    /** 点了不能传的行：只说一句原因，不发包、不改任何状态。 */
    private void explain(LocalTrackStatus.Row row) {
        switch (row.state) {
            case UPLOADED:
                setStatus(GuiText.format("gui.explainstone.upload.already", row.name));
                break;
            case UPLOADING:
            case RETRYING:
                setStatus(GuiText.format("gui.explainstone.upload.in_progress", row.name));
                break;
            case QUEUED:
                // 「当前正在传」要用 currentName 而不是 uploadingName：排在队里却被点的这一行，
                // 前面那首可能正在算哈希 / 等服务端受理（uploadingName 为 null），
                // 这时报"正在传：?"比不报还糟——占着位置的就是它，说清楚就行
                setStatus(GuiText.format("gui.explainstone.upload.in_queue", row.name,
                    Uploader.currentName() == null ? "?" : Uploader.currentName()));
                break;
            case BLOCKED:
                // 第二个参数只有「超限」那条用得上：上限是服务端说了算的（可能小于 32 MiB），
                // 写死在文案里就会指着 32 MiB 说"超过 32 MiB"
                setStatus(GuiText.format("gui.explainstone.upload.blocked." + row.reason,
                    row.name, String.format(java.util.Locale.ROOT, "%.0f",
                        Uploader.singleFileLimit() / 1048576.0D)));
                break;
            case NEED_RENAME:
                // 冲突只有两类：同内容异名（服务端已有这份内容，名字是 otherName）与
                // 同名异内容（这个名字被另一份内容占着）。两种情况都要求改名，点一下说清怎么做
                if (LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME.equals(row.reason)) {
                    setStatus(GuiText.format("gui.explainstone.upload.need_rename.other",
                        row.name, row.otherName == null ? "" : row.otherName));
                } else {
                    setStatus(GuiText.format("gui.explainstone.upload.need_rename.taken", row.name));
                }
                break;
            case REJECTED:
                // 已经在 rejected/ 里：这条不是"能不能传"，而是"它去哪了、原件在哪儿"。
                // 文案里点名那一格的全路径，玩家不必猜（客户端不自己打开它：点一行就弹文件
                // 管理器太重，而且这行本来就不是入口）
                setStatus(GuiText.format("gui.explainstone.upload.rejected." + row.reason,
                    row.name, String.format(java.util.Locale.ROOT, "%.0f",
                        Uploader.singleFileLimit() / 1048576.0D)));
                break;
            default:
                break;
        }
    }

    /** 指针是否落在列表矩形里（滚轮用；与 {@link #mouseClicked} 同一套横纵范围）。 */
    private boolean mouseOverRows() {
        int mx = org.lwjgl.input.Mouse.getX() * width / Math.max(1, mc.displayWidth);
        int my = height - org.lwjgl.input.Mouse.getY() * height / Math.max(1, mc.displayHeight) - 1;
        return mx >= contentLeft() && mx <= contentLeft() + contentWidth()
            && my >= listTop() && my < listRowsBottom();
    }

    @Override
    public void handleMouseInput() throws java.io.IOException {
        super.handleMouseInput();
        int wheel = org.lwjgl.input.Mouse.getEventDWheel();
        // 只在指针落在列表上时滚：这一页左栏也有按钮，指针停在按钮上滚轮却把列表滚走，
        // 玩家会以为"页面自己在动"（与点击用同一套命中范围）
        if (wheel == 0 || !mouseOverRows()) {
            return;
        }
        scroll = RowList.wheel(scroll, wheel, rows.size(), visibleRows());
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws java.io.IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(parent);
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    private void setStatus(String text) {
        status = text;
        statusFailed = false;
    }

    /**
     * 把上传通道（{@link UploadNotice}）里最新一条失败原因搬到状态行。
     *
     * <p>**这是聊天栏的替代品**：界面点出来的上传，失败不往聊天栏发，改在这里说。所以换完
     * 状态行还要标红——一句灰字混在"点可上传的行开始传"里，看起来像提示而不像错误。
     */
    private void applyNoticeIfAny() {
        if (UploadNotice.sequence() == seenNotice) {
            return;
        }
        seenNotice = UploadNotice.sequence();
        status = UploadNotice.text();
        statusFailed = status != null;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        if (!fits()) {
            // 只留一句提示：这个尺寸下再多画一行都会压到别的东西上
            drawCenteredString(fontRenderer, GuiText.format("gui.explainstone.window_too_small"),
                width / 2, height / 2 - 4, 0xD0D0D0);
            return;
        }
        // 标题竖排在界面最左边、上下居中：与主界面同一条口径，整串旋转 270°
        VerticalTitle.draw(fontRenderer, GuiText.format("gui.explainstone.upload.title"),
            Layout.titleLeft(), height, 0xFFFFFF);
        // 顶部什么都不写：列表上沿与左栏第一格同一条线（见 listTop），
        // 进度 / 排队那一句挪到列表下方、状态行上方。

        super.drawScreen(mouseX, mouseY, partialTicks);
        // 左栏的分隔线（按钮由 GuiButton 自己画）
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (!slot.isButton()) {
                drawRect(slot.x, slot.y, slot.x + slot.w, slot.y + slot.h, Sidebar.DIV_COLOR);
            }
        }

        drawRect(contentLeft() - 1, listTop() - 1,
            contentLeft() + contentWidth() + 1, listRowsBottom() + 1, 0x66000000);
        // 目录没到：每一行都判不出来（只能算"不知道"），干脆一条都不画——
        // 画成「可上传」再拒绝，比不画更像坏了。等服务端答复（通常一两秒）自然就出来
        if (!ClientCatalog.isKnown()) {
            drawWrapped(GuiText.format("gui.explainstone.upload.catalog_pending"),
                contentLeft() + 3, listTop() + 3, 0xFF5555);
        } else if (rows.isEmpty()) {
            drawWrapped(GuiText.format("gui.explainstone.upload.empty"),
                contentLeft() + 3, listTop() + 3, 0xA0A0A0);
        } else {
            drawRows();
        }

        // 列表下方：先一句进度 / 排队（真有任务才有，黄），再是状态行（灰，失败时红）。
        // 这两块一起向上长，列表按 statusRows() 让位——所以这里算行的口径必须和那边一致。
        List<String> lines = statusLines();
        int statusTop = Layout.statusTop(height, statusRows());
        String progress = hasProgress() ? progressLine() : null;
        if (progress != null) {
            // 真在发片用亮黄，只是排队用暗黄（与列表里那两行状态的颜色对得上）
            fontRenderer.drawString(progress, contentLeft(), statusTop,
                Uploader.uploadingName() != null ? 0xFFFF55 : 0xFFAA00);
            statusTop += LINE_H;
        }
        for (int i = 0; i < lines.size(); i++) {
            // 失败原因标红：灰字和"点可上传的行开始传"长得太像，玩家会当它是一句提示
            fontRenderer.drawString(lines.get(i), contentLeft(), statusTop + i * LINE_H,
                statusFailed ? 0xFF7070 : 0xD0D0D0);
        }
    }

    /** 列表里的整段提示（目录未到 / 空目录）：按列表宽度折行，不截断。 */
    private void drawWrapped(String text, int x, int y, int color) {
        List<String> lines = TextWrap.wrap(text, Math.max(20, contentWidth() - 3), measure());
        for (int i = 0; i < lines.size(); i++) {
            fontRenderer.drawString(lines.get(i), x, y + i * LINE_H, color);
        }
    }

    /** 画列表里的行（目录已知时才调）。 */
    private void drawRows() {
        int visible = visibleRows();
        for (int i = 0; i < visible; i++) {
            int index = scroll + i;
            if (index >= rows.size()) {
                break;
            }
            LocalTrackStatus.Row row = rows.get(index);
            int y = listTop() + i * ROW_H;
            String state = stateText(row);
            int stateW = fontRenderer.getStringWidth(state);
            fontRenderer.drawString(state, contentLeft() + 2, y + 2, stateColor(row.state));
            String size = mib(row.size);
            // 标出 Opus：不会解码 Opus 的客户端看不到这类曲目，上传者有权知道。
            // 拒收区那几行不标——它们的编码没读过（见 LocalMusicIndex.scanReject），
            // 而这一行也传不了，标上去只是噪音
            if (row.state != LocalTrackStatus.State.REJECTED && codecs.get(row.name) == Codec.OPUS) {
                size = size + " · Opus";
            }
            int sizeW = fontRenderer.getStringWidth(size);
            int sizeX = contentLeft() + contentWidth() - sizeW - 3;
            // 名字列从状态字后面起算。原来写死 {@code +56}：中文「已上传」够放，英文
            // 「Uploaded」或窄窗口（{@code MIN_W} 只保证「左栏 + 一行状态字 + 一点名字」）
            // 下 {@code sizeX - nameX} 会变成负的，**整列名字都不画**——那一行看起来就是没有名字。
            // 名字是「这行是哪首歌」的唯一线索，宽度不够时先让掉右边的大小/编码。
            int nameX = contentLeft() + Math.max(stateW + 6, 26);
            boolean showSize = sizeX - nameX > 24;
            int nameRight = showSize ? sizeX - 3 : contentLeft() + contentWidth() - 2;
            if (nameRight - nameX > 8) {
                // 行高固定 12：折行会把下面一行顶掉，只能省略号收尾
                fontRenderer.drawString(TextWrap.ellipsize(row.name, nameRight - nameX, measure()),
                    nameX, y + 2, 0xE0E0E0);
            }
            if (showSize) {
                fontRenderer.drawString(size, sizeX, y + 2, 0x808080);
            }
        }
    }

    private String stateText(LocalTrackStatus.Row row) {
        switch (row.state) {
            case UPLOADED:
                return GuiText.format("gui.explainstone.upload.state.uploaded");
            case UPLOADING:
                return GuiText.format("gui.explainstone.upload.state.uploading");
            case RETRYING:
                return GuiText.format("gui.explainstone.upload.state.retrying");
            case QUEUED:
                return GuiText.format("gui.explainstone.upload.state.queued");
            case BLOCKED:
                return GuiText.format("gui.explainstone.upload.state.blocked");
            case NEED_RENAME:
                return GuiText.format("gui.explainstone.upload.state.need_rename");
            case REJECTED:
                return GuiText.format("gui.explainstone.upload.state.rejected");
            default:
                return GuiText.format("gui.explainstone.upload.state.ready");
        }
    }

    private int stateColor(LocalTrackStatus.State state) {
        switch (state) {
            case UPLOADED:
                return 0x55FF55;
            case UPLOADING:
            case RETRYING:
                return 0xFFFF55;
            case QUEUED:
                return 0xFFAA00;
            case BLOCKED:
            case NEED_RENAME:
                return 0xFF5555;
            case REJECTED:
                // 比「不可上传」暗一点：那一类是"你还能改"，这一类是"它已经被挪走了"
                return 0xC04040;
            default:
                return 0xFFFFFF;
        }
    }

    private static String mib(long bytes) {
        if (bytes < 1024L * 1024L) {
            return (bytes / 1024L) + " KiB";
        }
        return (bytes / (1024L * 1024L)) + " MiB";
    }
}
