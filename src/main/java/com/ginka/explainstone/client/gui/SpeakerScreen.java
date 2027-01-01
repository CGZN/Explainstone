package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.client.ClientRefresh;
import com.ginka.explainstone.client.ClientSpeakerCache;
import com.ginka.explainstone.client.LocalStatusText;
import com.ginka.explainstone.client.SpeakerPlayback;
import com.ginka.explainstone.client.TrackLibrary;
import com.ginka.explainstone.logic.RejectGate;
import com.ginka.explainstone.playback.PlaybackClock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * **主界面**：左边一列动作，右边服务端目录（勾选 = 草稿）。
 *
 * <p>三条规则撑起整页：
 * <ol>
 *   <li>**列表只显示服务端目录里的曲目**（{@link ClientCatalog#names()}）。本机独有的文件不占这里的行，
 *       它们只在上传页里出现；</li>
 *   <li>**勾选就是草稿**，关界面即丢；没有草稿文件、没有钉子、没有暂停同步；</li>
 *   <li>**提交后以回执为准**：收到 {@code PlaylistCommitted} 就把勾选换成回执那一份，不做乐观更新。</li>
 * </ol>
 *
 * <p><b>布局</b>：动作全部在左栏（{@link Sidebar}），右侧只剩列表 + 状态行。左栏自上而下分四组：
 * 全局刷新 / 播放三键 → 勾选三键 → 提交 / 提交并播放 → 播放模式 / 新增音频文件。
 *
 * <p>左栏按钮与文字使用原版尺寸（20px 高、9px 字，与 Esc 菜单的按钮同大），三连按钮铺满整列、
 * 与其它按钮左右边缘对齐；音量 / 范围在**左栏底部**；播放模式在「新增音频文件」之上
 * （左栏没有再加分隔线）。按钮列的位置由 {@link Sidebar} 算，内容区由 {@link Layout} 算，
 * 这个类只管"点下去做什么"。
 *
 * <p><b>左栏分页</b>：完整左栏放得下时与上面完全一致；放不下时音量 / 范围与「全局刷新 +
 * 播放三键」保持原状，分隔线后的三组各占一页，用音量输入框上方并排的「上一页 / 下一页」
 * 切换；连分页也放不下时仍只画「窗口太小」。几何见 {@link Layout} 与 {@link Sidebar}。
 *
 * <p>不做的事：三模式界面（Edit / Latest / NowPlaying 三合一）、本地独有曲目进列表、「应用更改」/
 * 「加载当前播放列表」/「全部缓存」、冲突子页面、删除记录提示。完整界面见 PLAN 的 U13。
 */
@SideOnly(Side.CLIENT)
public class SpeakerScreen extends GuiScreen {

    private static final int BTN_REFRESH = 1;
    private static final int BTN_PLAY = 2;
    private static final int BTN_PAUSE = 3;
    private static final int BTN_STOP = 4;
    private static final int BTN_SELECT_ALL = 5;
    private static final int BTN_SELECT_NONE = 6;
    private static final int BTN_SELECT_INVERT = 7;
    private static final int BTN_SEND = 8;
    private static final int BTN_SEND_PLAY = 9;
    /**
     * 「新增音频文件」：进上传页（{@link UploadScreen}）。
     *
     * <p>它是**唯一的**上传入口——「上传…」与它是同一件事，两个名字只会让人以为这是两件事。
     * 「添加音乐」（打开本机文件夹）并进上传页的「打开文件夹」。
     */
    private static final int BTN_ADD_AUDIO = 10;
    /** 播放模式切换（顺序 / 单曲循环）：在左栏、「新增音频文件」之上。 */
    private static final int BTN_MODE = 11;
    /** 左栏分页：上一页 / 下一页（只在完整左栏放不下、改用分页时出现）。 */
    private static final int BTN_PAGE_PREV = 12;
    private static final int BTN_PAGE_NEXT = 13;

    /** 左栏分页的页数：分隔线后的三组各一页（勾选三键 / 提交两键 / 播放模式与新增音频文件）。 */
    private static final int PAGE_COUNT = 3;
    /**
     * 完整左栏（不分页）的下边界：8 行按钮格 + 3 条分隔线 = 221（{@code SidebarTest} 钉着它）。
     */
    private static final int FULL_SIDEBAR_BOTTOM = Layout.SIDE_TOP + 8 * Sidebar.BTN_STEP
        + 3 * Sidebar.DIV_H + Sidebar.BTN_H;
    /**
     * 分页时最高的那一页内容的下边界：固定区两行 + 分隔线 + 第 1 页三个勾选按钮 = 119。
     * 翻页按钮与页内容之间要留 {@link Layout#SIDE_PAGE_CONTENT_GAP}，两者都不许压住。
     */
    private static final int PAGED_CONTENT_BOTTOM = Layout.SIDE_TOP + 4 * Sidebar.BTN_STEP
        + Sidebar.DIV_H + Sidebar.BTN_H;

    private static final int ROW_H = Layout.ROW_H;
    private static final int LINE_H = Layout.LINE_H;
    /** 左栏底部输入框的位置/尺寸全在 {@link Layout} 里，这里只留名字。 */
    private static final int FIELD_W = Layout.SIDE_FIELD_W;
    private static final int FIELD_H = Layout.SIDE_FIELD_H;
    /** 提交等回执的时限（tick）：5 秒。 */
    private static final int SUBMIT_TIMEOUT_TICKS = 100;
    /**
     * 状态行里一条短消息挂多久（tick）：5 秒。
     *
     * <p>到期后回落到底部那句实时状态（{@code currentLine()}）。取值要够看清、又不能长期占着底部：
     * 刷新那类答复一秒内就到，5 秒足够读完；再长就又变成「信息永远压着状态」。
     */
    private static final int STATUS_TICKS = 100;
    /** 失败 / 拒收这类要看清的挂久一点（tick）：10 秒。 */
    private static final int STATUS_LONG_TICKS = 200;
    /** 重建列表行的间隔（tick）：20 = 1 秒。 */
    private static final int REFRESH_TICKS = 20;
    /** 快照超过这么久没更新，打开界面时才补问一次状态（单调毫秒）：2 秒。 */
    private static final long STATE_REFRESH_AGE_MS = 2000L;
    /**
     * 完整左栏的最低尺寸；低于 {@link #MIN_H} 时改用分页，连分页也放不下才只画「窗口太小」。
     *
     * <p>左栏 8 行按钮格 + 3 条分隔线的下边界是 221（`SidebarTest` 钉着它），而底部还要钉两个
     * 输入框（块高 34，块顶在 {@code height-40}，{@code GuiTextField} 的外框还要再上探 1px）：
     * 262 高时块顶 222、外框 221，正好不压住最下面那个按钮（底边 221）。再矮就不再按完整版式排，
     * 改为分页（见 {@link #pagedFits()}）；分页能否放下由 {@link Layout#fitsPaged} 判。
     *
     * <p>标题竖排到最左边，左栏整体让出 {@link Layout#TITLE_W} 一列，左栏宽 98：两侧留白各 6、
     * 右侧内容区至少留 107 → 6 + 12 + 98 + 6 + 107 + 6 = 235。
     */
    private static final int MIN_W = 235;
    private static final int MIN_H = 262;

    /** 当前打开着的那个界面（回执要找到它）。同一时刻最多一个。 */
    private static final class State {
        SpeakerScreen opened;
    }

    private static final State STATE = new State();

    private final BlockPos pos;
    /** 勾选（草稿）与显示行：全在 {@link TrackSelection} 里，这里只问结论。 */
    private final TrackSelection selection = new TrackSelection();
    /** 左栏。位置由它自己算，见 {@link Sidebar}。 */
    private Sidebar sidebar;
    /** 分页时当前页（0 起）；完整左栏放得下时不用它。 */
    private int page;
    /**
     * 点了翻页按钮、要在本轮鼠标事件结束后重建左栏：{@code GuiScreen.mouseClicked}
     * 正按 {@code buttonList} 派发点击，处理中不能就地清空 / 重排按钮列表。
     */
    private boolean sidebarDirty;
    private GuiButton prevPageButton;
    private GuiButton nextPageButton;
    /** 播放模式按钮：文案随快照变，所以要留引用（在左栏里）。 */
    private GuiButton modeButton;
    /**
     * 「提交并播放」按钮：勾选为空时要置灰，得留引用。
     *
     * <p>为什么灰而不是"点了没反应"：空勾选点它等于"清空列表并播放"，
     * 这是那种"手滑一次就要收拾半天"的动作，必须在按下去之前就拦住。
     */
    private GuiButton sendPlayButton;
    private int scroll;
    /**
     * 底部那行「刚才做了什么」（刷新 / 全选 / 提交…）。**到期会自己撤掉**，见 {@link TransientStatus}。
     *
     * <p>不用裸 {@code String}：设上就再没人清的话，「已请求刷新…（答复稍后到）」会一直挂着，
     * 底部永远回不到「正在播放 / 已暂停」。
     */
    private final TransientStatus status = new TransientStatus();
    /** 折行缓存（键 = 界面宽度 + 原文）：{@link #statusLines()} 每帧会被调多次，不该每帧重折。 */
    private String statusKey;
    private List<String> statusLines = java.util.Collections.emptyList();
    private boolean submitting;
    /**
     * 这次等待回执的是不是「提交并播放」。
     *
     * <p>两种动作的回执是同一个包（{@code PlaylistCommitted}，PLAN 4.7：只认回执），
     * 服务端不区分也不该为一句文案加字段，所以由客户端记住自己刚点了哪个。
     */
    private boolean submitPlays;
    /**
     * 这次等回执的是"点掉一首已经不在目录里的歌"：回执到了要在状态行说出它的名字。
     *
     * <p>{@code null} = 普通提交。文案由本地记住的这个名字来选，因为回执本身只有"现在有几首"。
     */
    private String removingName;
    private long submitDeadline;
    private long nextRefresh;
    private List<String> lastServerNames = new ArrayList<String>();
    /** 上次重算时目录可不可信（不可信 → 可信的这一刻也要重算一次，见 {@link #refreshRows}）。 */
    private boolean lastCatalogKnown;

    private GuiTextField volumeField;
    private GuiTextField rangeField;
    /**
     * 这两个框**被玩家改过**没有。
     *
     * <p>为什么必须记：打开界面时框里的值来自快照，快照没到就填的是默认值（100 / 32）。
     * 若关闭时无条件把框里的值发回去，**等于用默认值覆盖玩家在服务端设好的音量**。
     * 所以只有"玩家真的敲过"才发包；窗口重排时也要把未提交的编辑一起带过去（见 {@link #initGui()}）。
     */
    private boolean volumeEdited;
    private boolean rangeEdited;

    public SpeakerScreen(BlockPos pos) {
        this.pos = pos;
    }

    public BlockPos pos() {
        return pos;
    }

    @Override
    public void initGui() {
        // 重入（关上传页回到同一实例 / 重开）时上一条提交的回执可能已被 onGuiClosed 丢弃（AUD-C3-4）：
        // 清掉未决提交，别让旧截止时间变成假超时并拦截列表点击；窗口缩放（STATE.opened == this）保留它
        boolean reopened = STATE.opened != this;
        STATE.opened = this;
        if (reopened) {
            submitting = false;
            submitPlays = false;
            removingName = null;
            submitDeadline = 0L;
        }
        buttonList.clear();
        // 窗口尺寸一变 initGui 会重跑：先摘掉旧引用，别让 updateScreen 去改一个已经不在列表里的按钮
        sendPlayButton = null;
        modeButton = null;
        prevPageButton = null;
        nextPageButton = null;
        sidebarDirty = false;
        // 重排会重建输入框：先把玩家还没提交的编辑文本记下来，重建后再放回去，
        // 否则编辑标志还在、框里的字却回到快照值，关闭界面时就会用旧值把服务端配置覆盖掉（A-2）
        String pendingVolume = volumeEdited && volumeField != null ? volumeField.getText() : null;
        String pendingRange = rangeEdited && rangeField != null ? rangeField.getText() : null;
        if (!fits()) {
            // 太小：按钮与输入框都不建（看不见的按钮最容易被误点），字段置空让其余入口统一短路。
            // 输入框已经没了，编辑标志也一起清掉：之后放大回来不会拿默认值/旧文本误发覆盖（A-2）
            sidebar = buildSidebar();
            volumeField = null;
            rangeField = null;
            volumeEdited = false;
            rangeEdited = false;
            return;
        }
        rebuildSidebar();

        // 打开界面时补一份状态：服务端只在"状态变化"时推快照，方块静止时永远不推，于是刚进服、
        // 或者一块停着的方块，界面会一直写着"还没收到方块的状态"。
        //
        // **只在手上没有、或者太旧时才问**：刚播过的快照（2 秒内）进度本来就靠本机时钟累加，
        // 再问一次只是多一次往返。界面打开这一下不该让服务端白干一遍。
        ClientSpeakerCache.Snapshot existing = ClientSpeakerCache.get(pos);
        if (existing == null || existing.ageMs(PlaybackClock.nowMs()) > STATE_REFRESH_AGE_MS) {
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }

        buildFields();
        // 玩家在重排前敲过、还没提交的值原样放回，编辑标志保持为真（A-2）
        if (pendingVolume != null) {
            volumeField.setText(pendingVolume);
        }
        if (pendingRange != null) {
            rangeField.setText(pendingRange);
        }
        seedCheckedFromSnapshot();
        refreshRows(true);
        // 首帧就可能被画出来（updateScreen 晚一帧），所以这里先算一次；
        // 之后每 tick 由 updateScreen 跟着勾选刷新
        updateSendPlayEnabled();
        // 目录：服务端变化会主动 ANNOUNCE，这里只在"未知 / 答案太旧"时兜底问一次
        ClientCatalog.requestRefreshIfStale();
        // 行尾状态交给后台线程算（界面只读内存，见 TrackLibrary#playableStatus）
        TrackLibrary.requestPlayable(selection.rows());
    }

    /**
     * 不分页时的完整左栏：8 行按钮格、3 条分隔线（版式见 {@link Sidebar}）。
     *
     * <p>播放模式夹在最后一条分隔线与「新增音频文件」之间，**不再单独加线**：它和"新增音频文件"
     * 都属于"准备下一首"这一组，中间再切一刀只会让本来就短的一列更碎。
     */
    private Sidebar buildSidebar() {
        return new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(BTN_REFRESH, GuiText.format("gui.explainstone.sidebar.refresh"))
            .row3(BTN_PLAY, GuiText.format("gui.explainstone.play"),
                BTN_PAUSE, GuiText.format("gui.explainstone.pause"),
                BTN_STOP, GuiText.format("gui.explainstone.stop"))
            .divider()
            .button(BTN_SELECT_ALL, GuiText.format("gui.explainstone.sidebar.select_all"))
            .button(BTN_SELECT_NONE, GuiText.format("gui.explainstone.sidebar.select_none"))
            .button(BTN_SELECT_INVERT, GuiText.format("gui.explainstone.sidebar.select_invert"))
            .divider()
            .button(BTN_SEND, GuiText.format("gui.explainstone.send"))
            .button(BTN_SEND_PLAY, GuiText.format("gui.explainstone.send_play"))
            .divider()
            .button(BTN_MODE, modeLabel())
            .button(BTN_ADD_AUDIO, GuiText.format("gui.explainstone.sidebar.add_audio"));
    }

    /**
     * 分页时的左栏：固定区（全局刷新 + 播放三键 + 分隔线）原样保留，后面只放当前页那一组；
     * 翻页两键并排钉在音量输入块上方的那条分组线之上（见 {@link Sidebar#row2At}、
     * {@link Sidebar#dividerAt} 与 {@link Layout#sidePageBtnTop}）。
     */
    private Sidebar buildPagedSidebar() {
        Sidebar bar = new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(BTN_REFRESH, GuiText.format("gui.explainstone.sidebar.refresh"))
            .row3(BTN_PLAY, GuiText.format("gui.explainstone.play"),
                BTN_PAUSE, GuiText.format("gui.explainstone.pause"),
                BTN_STOP, GuiText.format("gui.explainstone.stop"))
            .divider();
        switch (page) {
            case 1:
                bar.button(BTN_SEND, GuiText.format("gui.explainstone.send"))
                    .button(BTN_SEND_PLAY, GuiText.format("gui.explainstone.send_play"));
                break;
            case 2:
                bar.button(BTN_MODE, modeLabel())
                    .button(BTN_ADD_AUDIO, GuiText.format("gui.explainstone.sidebar.add_audio"));
                break;
            default:
                bar.button(BTN_SELECT_ALL, GuiText.format("gui.explainstone.sidebar.select_all"))
                    .button(BTN_SELECT_NONE, GuiText.format("gui.explainstone.sidebar.select_none"))
                    .button(BTN_SELECT_INVERT, GuiText.format("gui.explainstone.sidebar.select_invert"));
                break;
        }
        bar.dividerAt(Layout.sidePageDividerTop(height));
        return bar.row2At(Layout.sidePageBtnTop(height),
            BTN_PAGE_PREV, GuiText.format("gui.explainstone.sidebar.page_prev"),
            BTN_PAGE_NEXT, GuiText.format("gui.explainstone.sidebar.page_next"));
    }

    /**
     * 按当前尺寸与页号重建左栏和按钮列表：完整左栏放得下 → 全部（与分页前逐项一致）；
     * 否则分页 → 固定区 + 当前页那一组 + 音量框上方两个翻页按钮。
     */
    private void rebuildSidebar() {
        if (page < 0 || page >= PAGE_COUNT) {
            page = 0;
        }
        sidebar = paged() ? buildPagedSidebar() : buildSidebar();
        sendPlayButton = null;
        modeButton = null;
        prevPageButton = null;
        nextPageButton = null;
        buttonList.clear();
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (!slot.isButton()) {
                continue;
            }
            // 原版 GuiButton：按钮高 20、9px 字，与 Esc 菜单的按钮同大
            GuiButton button = new GuiButton(slot.id, slot.x, slot.y, slot.w, slot.h, slot.label);
            buttonList.add(button);
            if (slot.id == BTN_SEND_PLAY) {
                sendPlayButton = button;
            } else if (slot.id == BTN_MODE) {
                modeButton = button;
            } else if (slot.id == BTN_PAGE_PREV) {
                prevPageButton = button;
            } else if (slot.id == BTN_PAGE_NEXT) {
                nextPageButton = button;
            }
        }
        if (prevPageButton != null) {
            prevPageButton.enabled = page > 0;
        }
        if (nextPageButton != null) {
            nextPageButton.enabled = page < PAGE_COUNT - 1;
        }
        updateSendPlayEnabled();
    }

    /**
     * 音量 / 范围两个框：钉在**左栏底部**，上下排两行。
     *
     * <p>用原版 {@code GuiTextField}（16px 高、9px 字），坐标就是界面坐标。
     */
    private void buildFields() {
        int x = Layout.sideLeft() + Layout.SIDE_LABEL_W;
        volumeField = newTextField(0, x, Layout.sideFieldY(height, 0));
        volumeField.setMaxStringLength(3);
        rangeField = newTextField(1, x, Layout.sideFieldY(height, 1));
        rangeField.setMaxStringLength(2);
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        volumeField.setText(String.valueOf(snapshot == null
            ? SpeakerTileEntity.VOLUME_DEFAULT : snapshot.volume));
        rangeField.setText(String.valueOf(snapshot == null
            ? SpeakerTileEntity.RANGE_DEFAULT : snapshot.audibleRange));
    }

    private GuiTextField newTextField(int id, int x, int y) {
        return new GuiTextField(id, fontRenderer, x, y, FIELD_W, FIELD_H);
    }

    /** 完整左栏（不分页）放得下吗：与分页前同一判据（见 {@link Layout#fits}）。 */
    private boolean fullFits() {
        return Layout.fits(width, height, MIN_W, MIN_H,
            FULL_SIDEBAR_BOTTOM, Layout.SIDE_FIELDS_H, statusLines().size());
    }

    /**
     * 分页排版放得下吗：固定区 + 最高那一页 + 翻页两键 + 底部两个输入框都要排得下，
     * 并且状态行折完之后右侧列表至少剩一行（见 {@link Layout#fitsPaged}）。
     */
    private boolean pagedFits() {
        return Layout.fitsPaged(width, height, MIN_W, PAGED_CONTENT_BOTTOM, statusLines().size());
    }

    /** 空间不足以放下完整左栏、但分页排得下 → 左栏分页。 */
    private boolean paged() {
        return !fullFits() && pagedFits();
    }

    /** 当前尺寸能不能画：完整左栏或分页至少有一种排得下。 */
    private boolean fits() {
        return fullFits() || pagedFits();
    }

    /**
     * 快照到了就按方块当前列表填 / 重种勾选：未改过草稿时接受新快照（AUD-C3-2），改过就不覆盖。
     */
    private void seedCheckedFromSnapshot() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            return;
        }
        if (selection.seedFromSnapshot(snapshot.tracks)) {
            // 勾选刚有内容 / 刚换了一份：缺失项要立刻补进列表，否则玩家看不到"这一首已经不在目录里"
            refreshRows(true);
        }
    }

    /**
     * 快照晚到或服务端改了值：把未被玩家编辑、也不在输入中的框回填成服务端值（A-1）。
     *
     * <p>两个条件都成立才写框：玩家敲过（{@code Edited}）或正聚焦在框里时，
     * 回填会把手上的输入顶掉。
     */
    private void syncFieldsFromSnapshot() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            return;
        }
        if (!volumeEdited && !volumeField.isFocused()) {
            String text = String.valueOf(snapshot.volume);
            if (!text.equals(volumeField.getText())) {
                volumeField.setText(text);
            }
        }
        if (!rangeEdited && !rangeField.isFocused()) {
            String text = String.valueOf(snapshot.audibleRange);
            if (!text.equals(rangeField.getText())) {
                rangeField.setText(text);
            }
        }
    }

    @Override
    public void onGuiClosed() {
        commitFields();
        if (STATE.opened == this) {
            STATE.opened = null;
        }
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    /** 服务端回执：以它为准换掉勾选（不做乐观更新，所以这里才是"成功"的唯一证据）。 */
    public static void onCommitted(BlockPos pos, List<String> tracks) {
        SpeakerScreen screen = STATE.opened;
        if (screen != null && screen.pos.equals(pos)) {
            screen.applyCommitted(tracks);
        }
    }

    /**
     * 服务端**整包拒收**了这次操作：把"提交中"停掉，状态行直接写原因。
     *
     * <p>聊天栏已经有一条同样的提示，这里再落到状态行是因为玩家的视线在界面上：
     * 只弹聊天的话，界面会停在"提交中…"直到超时，看起来像"服务端没反应"。
     *
     * <p>拒收回包不带坐标：只对"当前界面就是最近一次发出操作的目标方块"生效（{@link RejectGate}），
     * 避免 A 方块的拒收把刚打开的 B 方块界面回滚。
     */
    public static void onRejected(String message) {
        SpeakerScreen screen = STATE.opened;
        if (screen == null) {
            return;
        }
        // 回包不带坐标：只有当前界面的方块正是最近一次发操作的目标时才认这条拒收，
        // 避免把 A 方块的拒收套到刚打开的 B 方块界面（见 RejectGate）
        if (!RejectGate.accepts(screen.pos.toLong())) {
            return;
        }
        screen.submitting = false;
        screen.submitPlays = false;
        // 被拒的若是「点掉缺失项」，那一行本地已经没了：按快照填回去（见 rollbackRemovedMissing）
        screen.rollbackRemovedMissing();
        // 拒收原因要读清楚：挂久一点（10 秒）
        screen.setStatus(message, STATUS_LONG_TICKS);
    }

    /**
     * 撤回一次「点掉缺失项」：勾选按方块快照还原。
     *
     * <p>点缺失项是**本地先把它从行里去掉**再发整份提交（{@link #removeMissing}）：只要回执没回来，
     * 那一行就再也看不见了——{@link TrackSelection#seed(List)} 只种一次，重开界面才恢复。
     * 拒收与超时是同一件事的两面：没有回执就没有乐观状态，方块那份列表没变，而手上这份草稿
     * 已经和它不一致，只能拿快照填回去。
     *
     * <p>**只撤这一种**：普通提交被拒时玩家的勾选要留着让他改完重发，那不是"看不见的行"。
     */
    private void rollbackRemovedMissing() {
        if (removingName == null) {
            return;
        }
        removingName = null;
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            // 没有快照就没有可还原的凭据：不动手，别拿一张空表把勾选抹了
            return;
        }
        selection.replaceWith(snapshot.tracks);
        // 缺失项又回到列表末尾：重排一次（scroll 由 refreshRows 一起夹回范围）
        refreshRows(true);
        updateSendPlayEnabled();
    }

    private void applyCommitted(List<String> tracks) {
        String removed = removingName;
        removingName = null;
        selection.replaceWith(tracks);
        submitting = false;
        // 回执可能带回目录里没有的名字（服务端保留的缺失项）：重排一次，免得它们看不见
        refreshRows(true);
        if (removed != null) {
            // 点掉的缺失项走的是同一条回执，但要说"移除"而不是"提交"
            setStatus(GuiText.format("gui.explainstone.simple.removed", removed,
                String.valueOf(tracks.size())));
        } else {
            // 两种动作的回执是同一个包，文案按本地记住的不是哪一个动作来选
            // （服务端"勾选与列表一致→按普通播放处理"时也回这份回执，所以文案只说"已请求播放"）
            setStatus(GuiText.format(submitPlays
                ? "gui.explainstone.simple.committed_play"
                : "gui.explainstone.simple.committed", String.valueOf(tracks.size())));
        }
        submitPlays = false;
    }

    private void refreshRows(boolean force) {
        boolean catalogKnown = ClientCatalog.isKnown();
        List<String> names = ClientCatalog.names();
        if (!force && catalogKnown == lastCatalogKnown && names.equals(lastServerNames)) {
            return;
        }
        lastCatalogKnown = catalogKnown;
        lastServerNames = new ArrayList<String>(names);
        // 目录未知时**不下"缺失"结论**：名字集合空着，勾选项会全部被标成
        // "已不在目录"——而真相是"列表还没到"。等服务端真的给出列表，下一次才判定
        selection.updateCatalog(names, catalogKnown);
        scroll = RowList.clampScroll(scroll, selection.rows().size(), visibleRows());
        // 目录变了，行尾状态跟着作废（新曲目可能刚下好/刚被删）。
        // 作废是 TrackLibrary 那边做的（后台），这里只把新名单排进去查一遍。
        TrackLibrary.requestPlayable(selection.rows());
    }

    /**
     * 列表第一行的**网格**顶边。
     *
     * <p>比内容区顶边再低 1px（{@link Layout#ROW_TOP}）：背景框的边框画在 {@code listTop-1}，
     * 让这一行，框的上边才与左栏第一格的上边缘压在同一条线上。
     */
    private int listTop() {
        return Layout.contentTop() + Layout.ROW_TOP;
    }

    private int listLeft() {
        return Layout.contentLeft();
    }

    private int listWidth() {
        return Layout.contentWidth(width);
    }

    /**
     * 行右端那个"已下载 / 未下载 / 检查中"（每帧每行一次）。
     *
     * <p><b>不落盘</b>：每帧调 {@code TrackLibrary.hasPlayable} 的话，一帧十几行就是几十次
     * {@code stat}，机械盘 / 杀软下能把主线程按几十毫秒，听感就是"卡一下"。这里只读
     * {@link TrackLibrary#playableStatus} 的内存快照，没有就让后台去查、这一帧显示"检查中"。
     *
     * @return {@code null} = 还没查出来（界面显示"检查中"）
     */
    private Boolean playable(String name) {
        return TrackLibrary.playableStatus(name);
    }

    /**
     * 列表**背景框与命中范围**的下边界：最后一行网格的底边（见 {@link Layout#rowsBottom}）。
     *
     * <p>绘制与点击都用这一个。**不能**用 {@link Layout#listBottom}（"状态行之上、列表还能长到哪"）：
     * 那个值与行高除不尽（例如 262 高、一行状态时 (242 − 7) ÷ 12 余 7px），画出来就是底部那条
     * "只有底色、没有任何内容"的空行。
     */
    private int listRowsBottom() {
        return Layout.rowsBottom(height, statusLines().size());
    }

    private int visibleRows() {
        return Layout.visibleRows(height, statusLines().size());
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        if (sidebarDirty) {
            sidebarDirty = false;
            if (fits()) {
                rebuildSidebar();
            }
        }
        // 输入框为空 = 打开时窗口太小（initGui 提前返回）。这里不能再补建：尺寸没变之前
        // fits() 也可能因为状态行变短而转真，届时按 null 处理比临时造两个框更安全
        if (volumeField == null || rangeField == null) {
            return;
        }
        if (!fits()) {
            return;
        }
        syncFieldsFromSnapshot();
        volumeField.updateCursorCounter();
        rangeField.updateCursorCounter();
        long now = currentTick();
        // 快照可能比界面晚到一瞬；未改过草稿时新快照也要能重种（AUD-C3-2）
        seedCheckedFromSnapshot();
        if (now >= nextRefresh) {
            nextRefresh = now + REFRESH_TICKS;
            refreshRows(false);
        }
        // 状态行折行变化会改变可见行数（AUD-C3-5）：每 tick 夹一次 scroll，避免越界出空行
        scroll = RowList.clampScroll(scroll, selection.rows().size(), visibleRows());
        if (modeButton != null) {
            String label = modeLabel();
            if (!label.equals(modeButton.displayString)) {
                modeButton.displayString = label;
            }
        }
        // 勾选是"点一行就变"的，所以每 tick 同步一次（initGui 里算一次不够）。
        // 服务端也会拒收空列表（PacketRejected.EMPTY_TRACKS）——这里是第一道，
        // 目的只是别让人按下去之后才看到一句"不行"。
        updateSendPlayEnabled();
        if (submitting && now > submitDeadline) {
            submitting = false;
            submitPlays = false;
            // 超时与拒收同性质：方块没回执，它那份列表就没变（见 rollbackRemovedMissing）
            rollbackRemovedMissing();
            setStatus(GuiText.format("gui.explainstone.simple.submit_timeout"), STATUS_LONG_TICKS);
        }
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        switch (button.id) {
            case BTN_REFRESH:
                forceRefresh();
                break;
            case BTN_PLAY:
                send(PacketSpeakerAction.play(pos));
                setStatus(GuiText.format("gui.explainstone.status.playing"));
                break;
            case BTN_PAUSE:
                send(PacketSpeakerAction.pause(pos));
                setStatus(GuiText.format("gui.explainstone.status.paused"));
                break;
            case BTN_STOP:
                send(PacketSpeakerAction.stop(pos));
                setStatus(GuiText.format("gui.explainstone.status.stopped"));
                break;
            case BTN_SELECT_ALL:
                if (rejectWhileSubmitting()) {
                    break;
                }
                selection.selectAll();
                selectionChanged();
                break;
            case BTN_SELECT_NONE:
                if (rejectWhileSubmitting()) {
                    break;
                }
                selection.clear();
                selectionChanged();
                break;
            case BTN_SELECT_INVERT:
                if (rejectWhileSubmitting()) {
                    break;
                }
                selection.invert();
                selectionChanged();
                break;
            case BTN_SEND:
                submit();
                break;
            case BTN_SEND_PLAY:
                submitAndPlay();
                break;
            case BTN_ADD_AUDIO:
                commitFields();
                mc.displayGuiScreen(new UploadScreen(this, pos));
                break;
            case BTN_MODE: {
                PlayMode next = displayMode().nextActive();
                send(PacketSpeakerAction.mode(pos, next));
                // 不做乐观更新：按钮文案由快照刷新，这里只在状态行说一句"已切到哪"
                setStatus(GuiText.format("gui.explainstone.mode", GuiText.format(next.getTranslationKey())));
                break;
            }
            case BTN_PAGE_PREV:
            case BTN_PAGE_NEXT: {
                int target = page + (button.id == BTN_PAGE_PREV ? -1 : 1);
                if (target >= 0 && target < PAGE_COUNT) {
                    page = target;
                    sidebarDirty = true;
                }
                break;
            }
            default:
                break;
        }
    }

    /**
     * 「全局同步」：同步播放列表（丢弃草稿）、在播内容立即对账、重取删除账本、重扫本地目录，
     * 外加清掉"服务端没有 / 失败冷却"这类记忆。
     *
     * <p>动作全在 {@link ClientRefresh}（与 {@code /es reload} 同一条路），这里只负责
     * "扔掉草稿"、"重排一次手上的行"和"写一句话"。**草稿是界面状态**：勾选只活在
     * {@link TrackSelection} 里，动作层不认识它，所以清空这一步留在页面里做。
     * 目录是异步来的，所以状态行说的是"已请求"，不是"已刷新"——服务端的答复到了列表自己会变。
     */
    private void forceRefresh() {
        // 里面已经包含"单人里顺手重扫投放口 + 审计 store/"（U29），命令 /es reload 走同一条路
        ClientRefresh.forceAll();
        ClientRefresh.forceBlockState(pos);
        // 草稿是"还没提交的勾选"：刚按了同步，手上这份与方块对不上，丢掉重新勾。
        // **但"已提交"的列表不能跟着消失**：只调 clear() 的话 seeded 仍是 true，
        // 而 seed() 的判据是"只填一次、且只在玩家没动过时"——空草稿会被当成"玩家把勾选全取消了"，
        // 从此再也不填，界面永远是 0 首。
        // resetDraft() 一并放掉 seeded，下面的快照（或界面 tick 里补的那份）把它填回来。
        selection.resetDraft();
        seedCheckedFromSnapshot();
        updateSendPlayEnabled();
        nextRefresh = 0L;
        refreshRows(true);
        setStatus(GuiText.format("gui.explainstone.sidebar.refreshing"));
    }

    /** 三个勾选按钮点完：重排一次（缺失项状态会变）、刷新按钮置灰状态、回一句已选几首。 */
    private void selectionChanged() {
        scroll = RowList.clampScroll(scroll, selection.rows().size(), visibleRows());
        updateSendPlayEnabled();
        setStatus(GuiText.format("gui.explainstone.sidebar.selected",
            String.valueOf(selection.size())));
    }

    /**
     * 刷新「提交并播放」的可用性：勾选为空时置灰。
     *
     * <p>分页时第 0 / 2 页没有这个按钮（{@code sendPlayButton == null}），空引用直接跳过；
     * 否则缩小窗口触发 {@code initGui} 重排，或在这两页勾选列表时会崩。
     */
    private void updateSendPlayEnabled() {
        if (sendPlayButton != null) {
            sendPlayButton.enabled = !selection.isEmpty();
        }
    }

    /** 方块当前的播放模式；快照还没到就先按顺序显示（与方块实体的默认值一致）。 */
    private PlayMode displayMode() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        return snapshot == null ? PlayMode.SEQUENCE : snapshot.mode;
    }

    /** 按钮上的短文案（"顺序播放" / "单曲循环"）：长文案（英文 "In order (stops at the end)"）在同宽按钮里放不下。 */
    private String modeLabel() {
        return GuiText.format("gui.explainstone.mode.short." + displayMode().getId());
    }

    private void send(net.minecraftforge.fml.common.network.simpleimpl.IMessage message) {
        // 记下最近一次操作的目标：服务端拒收回包不带坐标，onRejected 靠它判断该不该动这个界面
        RejectGate.noteActionSent(pos.toLong());
        com.ginka.explainstone.net.ModNetwork.sendToServer(message);
    }

    /**
     * 等回执期间不许改草稿（AUD-C3-6）：三个勾选键与两个提交键同一口径拦截并直说。
     *
     * @return 真 = 这次操作被拦下
     */
    private boolean rejectWhileSubmitting() {
        if (!submitting) {
            return false;
        }
        setStatus(GuiText.format("gui.explainstone.simple.submitting"));
        return true;
    }

    /** 提交：没改动就不发（决策 X：编辑不发服务端），否则发整份勾选并等回执。 */
    private void submit() {
        if (rejectWhileSubmitting()) {
            return;
        }
        List<String> wanted = selection.list();
        List<String> current = currentTracks();
        if (wanted.equals(current)) {
            setStatus(GuiText.format("gui.explainstone.send.nochange"));
            return;
        }
        send(PacketSpeakerAction.tracks(pos, wanted));
        submitting = true;
        submitPlays = false;
        removingName = null;
        submitDeadline = currentTick() + SUBMIT_TIMEOUT_TICKS;
        setStatus(GuiText.format("gui.explainstone.simple.submitting"));
    }

    /**
     * 「提交并播放」（U21）：把当前勾选发上去，让服务端一次做完"替换列表 + 从第一首开头"。
     *
     * <p><b>为什么不在本地判断"草稿与列表一致就改发普通播放"</b>：客户端手里的列表是快照，
     * 可能滞后（方块实体的 NBT 同步会整份重置，D.21），拿它比会出现"该覆盖时没覆盖"——
     * 玩家明明改了勾选，服务端却按普通播放置之不理。一致性判断在服务端做
     * （{@code logic/SubmitAndPlay}），这里照发整份勾选。
     */
    private void submitAndPlay() {
        if (rejectWhileSubmitting()) {
            return;
        }
        if (selection.isEmpty()) {
            // 按钮此时是灰的，走不到；留着是因为"灰"只是视觉，键盘/鼠标事件仍可能进来
            setStatus(GuiText.format("gui.explainstone.simple.need_one"), STATUS_LONG_TICKS);
            return;
        }
        send(PacketSpeakerAction.tracksAndPlay(pos, selection.list()));
        submitting = true;
        submitPlays = true;
        removingName = null;
        submitDeadline = currentTick() + SUBMIT_TIMEOUT_TICKS;
        setStatus(GuiText.format("gui.explainstone.simple.submitting_play"));
    }

    private List<String> currentTracks() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        return snapshot == null ? new ArrayList<String>() : new ArrayList<String>(snapshot.tracks);
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        if (sidebarDirty) {
            sidebarDirty = false;
            rebuildSidebar();
        }
        if (volumeField == null || rangeField == null) {
            return;
        }
        // 输入框与界面同一套坐标（原版字号）
        if (volumeField.mouseClicked(mouseX, mouseY, mouseButton)) {
            rangeField.setFocused(false);
            return;
        }
        if (rangeField.mouseClicked(mouseX, mouseY, mouseButton)) {
            volumeField.setFocused(false);
            return;
        }
        commitFields();
        if (mouseButton != 0) {
            return;
        }
        int left = listLeft();
        if (mouseX < left || mouseX > left + listWidth()) {
            return;
        }
        // 下界用 >=：rowsBottom 是"最后一行之后"的那条线，落在线上不属于任何一行
        if (mouseY < listTop() || mouseY >= listRowsBottom()) {
            return;
        }
        List<String> rows = selection.rows();
        int index = RowList.indexAt(mouseY, listTop(), scroll, rows.size());
        if (index < 0 || index >= rows.size()) {
            return;
        }
        // **等回执期间不接受任何勾选**：原来只拦「缺失项」那一下，普通勾选照改，可回执一到
        // {@code applyCommitted} 会整份覆盖草稿——玩家那一下被静默丢掉，界面上还看不出为什么。
        // 现在一律不算数、并且直说「还在等回执」，别让人以为是点漏了。
        if (submitting) {
            setStatus(GuiText.format("gui.explainstone.simple.submitting"));
            return;
        }
        String name = rows.get(index);
        if (selection.isMissing(name)) {
            removeMissing(name);
            return;
        }
        selection.toggle(name);
        updateSendPlayEnabled();
    }

    /**
     * 点一行「已不在目录」：**取消勾选并立刻从方块列表里移除**。
     *
     * <p>为什么只是勾掉不够：这一行本来就来自方块的列表（快照里的名字），勾掉只是一份本地草稿；
     * 关掉界面再打开，{@link TrackSelection#seed(List)} 又把它从快照里填回来——玩家看到的就是
     * "怎么删都删不掉"。要它不再出现，只有把方块那份列表改掉：这里直接发一次 {@code SET_TRACKS}
     * （内容 = 剩下的草稿），仍以回执为准（{@link #applyCommitted}）。
     *
     * <p>代价（写在这里，免得以后当成 bug）：线上只有"整份列表"这一种写法，所以这一下会把
     * **当前草稿整体**提交上去，不只是这一首。回执文案直接说"方块现在有 N 首"，玩家一眼能看出
     * 自己那份草稿也一起落下去了。
     *
     * <p>**回执不来就撤回去**：这一行在本地已经从行里消失了，服务端要是拒收或超时，它就会一直
     * 隐身到重开界面（{@link TrackSelection#seed(List)} 只种一次）。收场在
     * {@link #rollbackRemovedMissing()}。
     */
    private void removeMissing(String name) {
        selection.toggle(name);
        updateSendPlayEnabled();
        scroll = RowList.clampScroll(scroll, selection.rows().size(), visibleRows());
        send(PacketSpeakerAction.tracks(pos, selection.list()));
        submitting = true;
        submitPlays = false;
        removingName = name;
        submitDeadline = currentTick() + SUBMIT_TIMEOUT_TICKS;
        setStatus(GuiText.format("gui.explainstone.simple.removing", name));
    }

    /** 指针是否落在列表矩形里（滚轮用；与 {@link #mouseClicked} 同一套横纵范围）。 */
    private boolean mouseOverRows() {
        int mx = org.lwjgl.input.Mouse.getX() * width / Math.max(1, mc.displayWidth);
        int my = height - org.lwjgl.input.Mouse.getY() * height / Math.max(1, mc.displayHeight) - 1;
        return mx >= listLeft() && mx <= listLeft() + listWidth()
            && my >= listTop() && my < listRowsBottom();
    }

    @Override
    public void handleMouseInput() throws java.io.IOException {
        super.handleMouseInput();
        int wheel = org.lwjgl.input.Mouse.getEventDWheel();
        // 只在指针落在列表上时滚：左栏那一片也是按钮，停在那儿滚轮却把列表滚走像"页面自己在动"
        if (wheel == 0 || !mouseOverRows()) {
            return;
        }
        scroll = RowList.wheel(scroll, wheel, selection.rows().size(), visibleRows());
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws java.io.IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
            mc.displayGuiScreen(null);
            return;
        }
        if (keyCode == org.lwjgl.input.Keyboard.KEY_RETURN) {
            commitFields();
            return;
        }
        if (volumeField == null || rangeField == null) {
            super.keyTyped(typedChar, keyCode);
            return;
        }
        // 只收数字：音量 0–100、范围 8–48，多打的字符直接丢
        if (typedChar >= '0' && typedChar <= '9') {
            if (volumeField.isFocused()) {
                volumeField.textboxKeyTyped(typedChar, keyCode);
                volumeEdited = true;
                return;
            }
            if (rangeField.isFocused()) {
                rangeField.textboxKeyTyped(typedChar, keyCode);
                rangeEdited = true;
                return;
            }
        }
        // 删除键也算"改过"：否则把 100 删成 1 之后离开，界面显示 1、方块还是 100
        if (keyCode == org.lwjgl.input.Keyboard.KEY_BACK || keyCode == org.lwjgl.input.Keyboard.KEY_DELETE) {
            if (volumeField.isFocused()) {
                volumeField.textboxKeyTyped(typedChar, keyCode);
                volumeEdited = true;
                return;
            }
            if (rangeField.isFocused()) {
                rangeField.textboxKeyTyped(typedChar, keyCode);
                rangeEdited = true;
                return;
            }
        }
        super.keyTyped(typedChar, keyCode);
    }

    /**
     * 把编辑过的输入框夹到合法区间并发出；**没编辑过就什么都不做**。
     *
     * <p>这一条不是优化而是正确性：界面打开时若快照还没到，框里是默认值，
     * 无条件发出去会把玩家在服务端设好的音量/范围改掉。
     */
    private void commitFields() {
        if (volumeField == null || rangeField == null) {
            return;
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (volumeEdited) {
            volumeEdited = false;
            Integer volume = parseFieldValue(volumeField.getText(), SpeakerTileEntity.VOLUME_MIN, SpeakerTileEntity.VOLUME_MAX);
            if (volume == null) {
                // 空串 / 解析失败不发 SET（AUD-C3-1）；快照不为 null 才回填，null 时不同步默认值
                restoreFieldText(volumeField, snapshot == null ? null : Integer.valueOf(snapshot.volume));
            } else {
                volumeField.setText(String.valueOf(volume.intValue()));
                send(PacketSpeakerAction.volume(pos, volume.intValue()));
            }
        }
        if (rangeEdited) {
            rangeEdited = false;
            Integer range = parseFieldValue(rangeField.getText(), SpeakerTileEntity.RANGE_MIN, SpeakerTileEntity.RANGE_MAX);
            if (range == null) {
                restoreFieldText(rangeField, snapshot == null ? null : Integer.valueOf(snapshot.audibleRange));
            } else {
                rangeField.setText(String.valueOf(range.intValue()));
                send(PacketSpeakerAction.range(pos, range.intValue()));
            }
        }
    }

    /** 非法 / 空输入后的回填：只有拿到快照值才写框；快照为 null 时保持原样，不塞默认值（AUD-C3-1）。 */
    private void restoreFieldText(GuiTextField field, Integer snapshotValue) {
        if (snapshotValue != null) {
            field.setText(String.valueOf(snapshotValue.intValue()));
        }
    }

    /**
     * 音量 / 范围输入框文本的纯解析：空串、只有空白、不是整数都返回 null（调用方据此不发包，
     * AUD-C3-1）；合法整数夹到 [min, max]。
     */
    static Integer parseFieldValue(String text, int min, int max) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int value;
        try {
            value = Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            return null;
        }
        return Integer.valueOf(Math.max(min, Math.min(max, value)));
    }

    private int parse(GuiTextField field, int fallback, int min, int max) {
        Integer value = parseFieldValue(field == null ? null : field.getText(), min, max);
        return value == null ? fallback : value.intValue();
    }

    private void setStatus(String text) {
        setStatus(text, STATUS_TICKS);
    }

    /** 同上，自己指定挂多久（失败原因给 {@link #STATUS_LONG_TICKS}）。 */
    private void setStatus(String text, int ticks) {
        status.set(text, currentTick(), ticks);
    }

    private TextWrap.Measure measure() {
        return new TextWrap.Measure() {
            @Override
            public int of(String text) {
                return fontRenderer == null ? text.length() * 6 : fontRenderer.getStringWidth(text);
            }
        };
    }

    /**
     * 底部状态行：按内容区宽度折行，宽度或文案变了就重算。
     *
     * <p>**折行，不截断**：{@code trimStringToWidth} 会把"找不到相应音频文件：999（先 /es list
     * 看编号）"在窄窗口里砍成半句，玩家看不到括号里的补救办法，也没有任何别的途径能看到。
     */
    private List<String> statusLines() {
        String text = status.text(currentTick());
        if (text == null) {
            // 短消息过期了（或从来没设过）：回落到底部那句实时状态
            text = currentLine();
        }
        String key = width + "|" + height + "|" + text;
        if (!key.equals(statusKey)) {
            statusKey = key;
            statusLines = TextWrap.wrap(text, Math.max(20, listWidth()), measure());
        }
        return statusLines;
    }

    /** 列表里的整段提示（空列表 / 还没收到目录）：按列表宽度折行，不截断。 */
    private void drawWrapped(String text, int x, int y, int color) {
        List<String> lines = TextWrap.wrap(text, Math.max(20, listWidth() - 3), measure());
        for (int i = 0; i < lines.size(); i++) {
            fontRenderer.drawString(lines.get(i), x, y + i * LINE_H, color);
        }
    }

    private long currentTick() {
        return mc.world == null ? 0L : mc.world.getTotalWorldTime();
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        if (!fits() || volumeField == null || rangeField == null) {
            drawCenteredString(fontRenderer, GuiText.format("gui.explainstone.window_too_small"),
                width / 2, height / 2 - 4, 0xD0D0D0);
            return;
        }
        // 标题竖排在界面最左边、上下居中：整串横排文字旋转 270°，不是逐字换行
        drawVerticalTitle(blockTitle());

        super.drawScreen(mouseX, mouseY, partialTicks);
        // 左栏的分隔线（按钮由 GuiButton 自己画）
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (!slot.isButton()) {
                drawRect(slot.x, slot.y, slot.x + slot.w, slot.y + slot.h, Sidebar.DIV_COLOR);
            }
        }

        drawRect(listLeft() - 1, listTop() - 1,
            listLeft() + listWidth() + 1, listRowsBottom() + 1, 0x66000000);
        List<String> rows = selection.rows();
        if (rows.isEmpty()) {
            drawWrapped(GuiText.format(ClientCatalog.isUnavailable()
                    ? "gui.explainstone.catalog_unavailable"
                    : ClientCatalog.isKnown()
                        ? "gui.explainstone.simple.empty"
                        : "gui.explainstone.waiting_catalog"),
                listLeft() + 3, listTop() + 3, 0xA0A0A0);
        }
        int top = listTop();
        int visible = visibleRows();
        for (int i = 0; i < visible; i++) {
            int index = scroll + i;
            if (index >= rows.size()) {
                break;
            }
            String name = rows.get(index);
            int y = top + i * ROW_H;
            boolean on = selection.isChecked(name);
            drawRect(listLeft(), y, listLeft() + 10, y + 10, on ? 0xFF3A7D3A : 0xFF303030);
            if (on) {
                drawRect(listLeft() + 2, y + 2, listLeft() + 8, y + 8, 0xFF7BE07B);
            }
            boolean gone = selection.isMissing(name);
            Boolean cached = gone ? Boolean.TRUE : playable(name);
            String state = GuiText.format(gone
                ? "gui.explainstone.status.gone"
                : cached == null ? "gui.explainstone.status.checking"
                : cached.booleanValue() ? "gui.explainstone.status.cached"
                : "gui.explainstone.status.pending");
            int stateW = fontRenderer.getStringWidth(state);
            // 名字放不下就省略号收尾：行高固定 12，折行会顶掉下一行；硬画则会盖住右边的状态字
            int nameMaxW = listWidth() - 14 - stateW - 3;
            String shown = nameMaxW > 8 ? TextWrap.ellipsize(name, nameMaxW, measure()) : name;
            // 缺失项用暗红：与"未下载"区分开，一眼能看出这一首不是本机没下、而是服务端目录里没了
            fontRenderer.drawString(shown, listLeft() + 14, y + 2,
                gone ? 0xB07A7A : (on ? 0xFFFFFF : 0xC0C0C0));
            fontRenderer.drawString(state, listLeft() + listWidth() - stateW - 3,
                y + 2, gone ? 0xB07A7A : 0x808080);
        }

        // 底部：音量 / 范围（输入框）＋ 状态行
        drawFields();
        List<String> lines = statusLines();
        int statusTop = Layout.statusTop(height, lines.size());
        for (int i = 0; i < lines.size(); i++) {
            fontRenderer.drawString(lines.get(i), listLeft(), statusTop + i * LINE_H, 0xD0D0D0);
        }
    }

    /**
     * 音量 / 范围：钉在左栏底部，标签在框左侧、与框垂直居中。
     *
     * <p>标签用原版默认字体（9px）画，与输入框里的字同大；框直接调 {@code drawTextBox()}。
     */
    private void drawFields() {
        drawField(volumeField, GuiText.format("gui.explainstone.volume"), Layout.sideFieldY(height, 0));
        drawField(rangeField, GuiText.format("gui.explainstone.range"), Layout.sideFieldY(height, 1));
    }

    private void drawField(GuiTextField field, String label, int y) {
        fontRenderer.drawString(label, Layout.sideLeft(),
            y + (FIELD_H - fontRenderer.FONT_HEIGHT) / 2, 0xC0C0C0);
        field.drawTextBox();
    }

    /**
     * 标题：用方块自己的名字（颂美铃 / 讲解石），拿不到才用通用标题。
     *
     * <p>标题不能固定写 {@code gui.explainstone.title}（"讲解石"）：两种方块共用一个界面，
     * 右键颂美铃也显示"讲解石"就错了，标题必须跟着方块走。
     */
    private String blockTitle() {
        if (mc != null && mc.world != null) {
            IBlockState state = mc.world.getBlockState(pos);
            Block block = state.getBlock();
            if (block instanceof SpeakerBlock) {
                String name = block.getLocalizedName();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        }
        return GuiText.format("gui.explainstone.title");
    }

    /**
     * 竖排标题：整串横排文字顺时针旋转 270°，贴界面最左边、上下居中
     * （见 {@link VerticalTitle#draw}）。
     *
     * <p>字号用原版默认字体（9px）：它仍然是"玩家一眼要找的标题"，与正文同大。
     * 名字比页面还高时在顶端画省略号，不会排到页边之外。
     */
    private void drawVerticalTitle(String text) {
        VerticalTitle.draw(fontRenderer, text, Layout.titleLeft(), height, 0xFFFFFF);
    }

    /**
     * 没有临时文案时显示：正在播什么 / 勾了几首（暂停时补一句是谁按的）。
     *
     * <p><b>停止态不念曲名</b>：停止时服务端把下标归零（{@code tile.stop()}），
     * 若照着 {@code current} 取名字，"刚点了停止""这块从来没播过"都会说"正在播放：第一首"
     * ——**没有在播，却点了一首的名**。所以只有真的在播（{@link PlaybackState#hasProgress()}，
     * 即播放中或暂停）才念曲名；停止态说"未播放"，暂停态也不说"正在播放"，单独一句"已暂停"。
     */
    private String currentLine() {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            return GuiText.format("gui.explainstone.simple.no_snapshot");
        }
        String count = String.valueOf(selection.size());
        if (!snapshot.state.hasProgress() || snapshot.tracks.isEmpty()) {
            return GuiText.format("gui.explainstone.simple.line_stopped", count);
        }
        String track = snapshot.current >= 0 && snapshot.current < snapshot.tracks.size()
            ? snapshot.tracks.get(snapshot.current) : "—";
        String line = GuiText.format(snapshot.state == PlaybackState.PAUSED
            ? "gui.explainstone.simple.line_paused"
            : "gui.explainstone.simple.line", track, count);
        // 「由 X 暂停」：只在真的暂停且知道是谁的时候加。播放中/停止时没有归属可谈
        if (snapshot.state == PlaybackState.PAUSED && !snapshot.operator.isEmpty()) {
            line = line + " " + GuiText.format("gui.explainstone.simple.by", snapshot.operator);
        }
        // 本机轴单独一行：服务端在播不代表这台机器可播 / 在出声（决策 DM）
        if (snapshot.state == PlaybackState.PLAYING) {
            line = line + "\n" + GuiText.format("gui.explainstone.simple.local",
                LocalStatusText.summary(SpeakerPlayback.localState(pos)));
        }
        return line;
    }

    /** 上传界面关闭时回来，列表可能已经有新曲目了。 */
    void onUploadScreenClosed() {
        // 刚传完文件：目录确实变了，这里值得强制问一次（与"打开界面"的按需刷新不同）
        ClientCatalog.requestRefresh();
        nextRefresh = 0L;
        refreshRows(true);
    }
}
