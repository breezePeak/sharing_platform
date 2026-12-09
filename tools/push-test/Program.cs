using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace PushTest
{
    internal sealed class PushForm : Form
    {
        private readonly TextBox platform = new TextBox { Text = "http://127.0.0.1:8080", MaxLength = 1024 };
        private readonly ComboBox mode = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList };
        private readonly TextBox callerId = new TextBox { MaxLength = 100 };
        private readonly TextBox localRoot = new TextBox { ReadOnly = true };
        private readonly ComboBox productType = new ComboBox { MaxLength = 100, DropDownStyle = ComboBoxStyle.DropDown, AccessibleName = "产品类别" };
        private readonly Label productTypeInfo = new Label { Dock = DockStyle.Fill, AutoEllipsis = true, Text = "展开下拉框获取产品类别" };
        private readonly TextBox xmlFile = new TextBox { ReadOnly = true, AccessibleName = "已选择的任务通知单" };
        private readonly GroupBox productBox = new GroupBox { Text = "从本机选择文件夹", Height = 172, Dock = DockStyle.Top, Padding = new Padding(8), Margin = new Padding(3, 9, 3, 3) };
        private readonly NumericUpDown seconds = new NumericUpDown { Minimum = 1, Maximum = 86400, Value = 120 };
        private readonly CheckBox receive = new CheckBox { Text = "由本工具签收回调", Checked = true, AutoSize = true };
        private readonly TextBox feedback = new TextBox { Text = PushRun.DefaultFeedback, MaxLength = 1024 };
        private readonly TextBox completion = new TextBox { Text = PushRun.DefaultCompletion, MaxLength = 1024 };
        private readonly DataGridView products = new DataGridView();
        private readonly Button start = new Button { Text = "发起推送", AutoSize = true, Padding = new Padding(12, 2, 12, 2) };
        private readonly Button stop = new Button { Text = "停止联调", AutoSize = true, Enabled = false };
        private readonly TextBox log = new TextBox { Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical, Dock = DockStyle.Fill };
        private CancellationTokenSource closing;
        private string generatedNotice;
        private Task<string> manualNotice;
        private bool localPlatform = true;
        private Dictionary<string, Dictionary<string, object>> productTypes;
        private int productTypesRequest;
        private bool loadingProductTypes;
        private bool updatingProductTypes;

        internal PushForm()
        {
            Text = "中心平台推送与拉取联调工具";
            StartPosition = FormStartPosition.CenterScreen;
            AutoScaleMode = AutoScaleMode.Dpi;
            ClientSize = new Size(810, 720);
            MinimumSize = new Size(650, 635);
            Font = new Font("Microsoft YaHei UI", 9F);
            var layout = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(18), ColumnCount = 1, RowCount = 6 };
            for (var i = 0; i < 5; i++) layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            Controls.Add(layout);

            var heading = new Label { Text = Text, AutoSize = true, Font = new Font(Font.FontFamily, 15F, FontStyle.Bold) };
            layout.Controls.Add(heading, 0, 0);
            var intro = new Label { AutoSize = true, Margin = new Padding(3, 5, 3, 12) };
            layout.Controls.Add(intro, 0, 1);

            var inputs = new TableLayoutPanel { Dock = DockStyle.Top, AutoSize = true, ColumnCount = 4, RowCount = 9 };
            inputs.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            inputs.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            inputs.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            inputs.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
            mode.Items.AddRange(new object[] { "推送联调", "拉取联调" });
            Field(inputs, "联调模式", mode, 0, 0, 3);
            Field(inputs, "平台地址", platform, 0, 1, 3);
            Field(inputs, "调用方（选填）", callerId, 0, 2);
            Field(inputs, "等待时间（秒）", seconds, 2, 2);
            platform.TextChanged += delegate
            {
                Uri address;
                if (!Uri.TryCreate(platform.Text.Trim(), UriKind.Absolute, out address)
                    || (address.Scheme != "http" && address.Scheme != "https") || address.IsLoopback == localPlatform) return;
                localPlatform = address.IsLoopback;
                receive.Checked = localPlatform;
            };
            var loadXml = new Button { Text = "导入 XML…", AutoSize = true };
            var clearXml = new Button { Text = "手工填写", AutoSize = true, Enabled = false };
            var fileRow = new TableLayoutPanel { AutoSize = true, ColumnCount = 3, RowCount = 1, Margin = Padding.Empty };
            fileRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            fileRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            fileRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            xmlFile.Dock = DockStyle.Fill;
            fileRow.Controls.Add(xmlFile, 0, 0);
            fileRow.Controls.Add(loadXml, 1, 0);
            fileRow.Controls.Add(clearXml, 2, 0);
            Field(inputs, "任务通知单", fileRow, 0, 3, 3);
            loadXml.Click += delegate
            {
                using (var dialog = new OpenFileDialog { Filter = "XML 文件 (*.xml)|*.xml", CheckFileExists = true })
                    if (dialog.ShowDialog(this) == DialogResult.OK)
                    {
                        generatedNotice = null;
                        ClearManualNotice();
                        xmlFile.Text = dialog.FileName;
                    }
            };
            clearXml.Click += delegate { generatedNotice = null; xmlFile.Clear(); };
            var browse = new Button { Text = "浏览…", AutoSize = true, AccessibleName = "浏览本机源文件夹" };
            var folderRow = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, RowCount = 1, Margin = Padding.Empty };
            folderRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            folderRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            localRoot.AccessibleName = "本机源文件夹路径";
            localRoot.Dock = DockStyle.Fill;
            folderRow.Controls.Add(localRoot, 0, 0);
            folderRow.Controls.Add(browse, 1, 0);
            var refreshTypes = new Button { Text = "刷新", AutoSize = true, AccessibleName = "刷新产品类别" };
            var typePicker = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, RowCount = 2, Margin = Padding.Empty };
            typePicker.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            typePicker.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            typePicker.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            typePicker.RowStyles.Add(new RowStyle(SizeType.Absolute, 20));
            productType.Dock = DockStyle.Fill;
            typePicker.Controls.Add(productType, 0, 0);
            typePicker.Controls.Add(refreshTypes, 1, 0);
            typePicker.Controls.Add(productTypeInfo, 0, 1);
            typePicker.SetColumnSpan(productTypeInfo, 2);
            Field(inputs, "产品类别", typePicker, 0, 4);
            Field(inputs, "本机源文件夹", folderRow, 2, 4);
            Shown += async delegate { if (!IsPull) await LoadProductTypes(); };
            productType.DropDown += async delegate { if (productTypes == null) await LoadProductTypes(); };
            refreshTypes.Click += async delegate { await LoadProductTypes(); };
            var selectFiles = new Button { Text = "从平台仓库选文件或文件夹…", AutoSize = true };
            var previewNotice = new Button { Text = "查看任务单 XML…", AutoSize = true };
            var saveNotice = new Button { Text = "另存 XML…", AutoSize = true, Enabled = false };
            var noticeActions = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill };
            noticeActions.Controls.AddRange(new Control[] { selectFiles, previewNotice, saveNotice });
            inputs.Controls.Add(noticeActions, 0, 5);
            inputs.SetColumnSpan(noticeActions, 4);
            xmlFile.TextChanged += delegate
            {
                var manual = xmlFile.Text.Length == 0;
                var generated = generatedNotice != null;
                folderRow.Enabled = productBox.Enabled = manual;
                typePicker.Enabled = selectFiles.Enabled = manual || generated;
                saveNotice.Enabled = generated;
                clearXml.Enabled = !manual;
            };
            selectFiles.Click += delegate { SelectRepositoryFiles(); };
            previewNotice.Click += async delegate
            {
                previewNotice.Enabled = false;
                try { await PreviewNotice(); }
                finally { if (!IsDisposed) previewNotice.Enabled = true; }
            };
            saveNotice.Click += delegate { SaveNotice(); };
            platform.TextChanged += ResetProductTypes;
            callerId.TextChanged += ResetProductTypes;
            productType.TextChanged += delegate
            {
                if (updatingProductTypes) return;
                ClearGeneratedNotice();
                ShowProductTypeInfo();
            };
            receive.Anchor = AnchorStyles.Left;
            inputs.Controls.Add(receive, 0, 6);
            inputs.SetColumnSpan(receive, 4);
            Field(inputs, "doAsk 地址", feedback, 0, 7, 3);
            Field(inputs, "doComplete 地址", completion, 0, 8, 3);
            receive.CheckedChanged += delegate { feedback.Enabled = completion.Enabled = IsPull || receive.Checked; };
            layout.Controls.Add(inputs, 0, 2);

            var productLayout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2 };
            productLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            productLayout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            var addFolder = new Button { Text = "选择文件夹…", AutoSize = true, Enabled = false, Anchor = AnchorStyles.Left };
            browse.Click += delegate
            {
                var selected = BrowseFolder("请选择与平台源根引用对应的本机文件夹。", localRoot.Text);
                if (selected == null) return;
                localRoot.Text = selected;
                ClearManualNotice();
                addFolder.Enabled = true;
            };
            addFolder.Click += async delegate { await AddProductFolder(); };
            products.Dock = DockStyle.Fill;
            products.BackgroundColor = SystemColors.Window;
            products.RowHeadersWidth = 28;
            products.AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.Fill;
            products.SelectionMode = DataGridViewSelectionMode.CellSelect;
            products.AccessibleName = "待推送文件夹";
            products.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "源根下的文件夹（任务单会列出其中的文件）", MaxInputLength = 1000 });
            products.CellValueChanged += delegate { ClearManualNotice(); };
            products.RowsAdded += delegate { ClearManualNotice(); };
            products.RowsRemoved += delegate { ClearManualNotice(); };
            productLayout.Controls.Add(addFolder, 0, 0);
            productLayout.Controls.Add(products, 0, 1);
            productBox.Controls.Add(productLayout);
            layout.Controls.Add(productBox, 0, 3);

            var openPullConfig = new Button { Text = "打开平台拉取配置", AutoSize = true };
            openPullConfig.Click += delegate
            {
                try
                {
                    var address = Address(platform.Text, false);
                    Process.Start(new ProcessStartInfo(address.AbsoluteUri.TrimEnd('/') + "/config/routes#pull-config") { UseShellExecute = true });
                }
                catch (Exception error) { Append("无法打开拉取配置：" + error.Message); }
            };
            var actions = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false };
            actions.Controls.AddRange(new Control[] { start, stop, openPullConfig });
            mode.SelectedIndexChanged += delegate
            {
                var pull = IsPull;
                foreach (Control control in inputs.Controls)
                {
                    var row = inputs.GetRow(control);
                    if (row >= 2 && row <= 6) control.Visible = !pull;
                }
                productBox.Visible = !pull;
                openPullConfig.Visible = pull;
                feedback.Enabled = completion.Enabled = pull || receive.Checked;
                start.Text = pull ? "开始接收拉取回调" : "发起推送";
                intro.Text = pull ? "开始接收后，在平台手动扫描。请保持监听，直到收到完成回调。"
                    : "可从平台仓库选文件、本机选文件夹，或导入现有 XML。";
            };
            mode.SelectedIndex = 0;
            start.Click += Start;
            stop.Click += delegate { if (closing != null) closing.Cancel(); };
            layout.Controls.Add(actions, 0, 4);
            var result = new GroupBox { Text = "任务进度与结果", Dock = DockStyle.Fill, Padding = new Padding(8) };
            log.AccessibleName = "任务进度与结果";
            log.BackColor = SystemColors.Window;
            result.Controls.Add(log);
            layout.Controls.Add(result, 0, 5);
        }

        private bool IsPull { get { return mode.SelectedIndex == 1; } }

        private static void Field(TableLayoutPanel parent, string label, Control control, int column, int row, int span = 1)
        {
            parent.Controls.Add(new Label { Text = label, Anchor = AnchorStyles.Left, AutoSize = true }, column, row);
            control.AccessibleName = label;
            control.Dock = DockStyle.Fill;
            parent.Controls.Add(control, column + 1, row);
            if (span > 1) parent.SetColumnSpan(control, span);
        }

        private string BrowseFolder(string description, string initial)
        {
            using (var dialog = new FolderBrowserDialog { Description = description, SelectedPath = initial, ShowNewFolderButton = false })
                return dialog.ShowDialog(this) == DialogResult.OK ? dialog.SelectedPath : null;
        }

        private async Task LoadProductTypes()
        {
            if (loadingProductTypes) return;
            var request = ++productTypesRequest;
            loadingProductTypes = true;
            productTypeInfo.Text = "正在加载产品类别…";
            try
            {
                var options = await PushRun.LoadProductTypes(Address(platform.Text, false), callerId.Text.Trim());
                if (IsDisposed || request != productTypesRequest) return;
                productTypes = options;
                SetProductTypeItems(options.Keys.OrderBy(code => code, StringComparer.Ordinal));
                ShowProductTypeInfo();
            }
            catch (Exception error)
            {
                if (!IsDisposed && request == productTypesRequest) productTypeInfo.Text = "加载产品类别失败。" + error.Message;
            }
            finally { if (request == productTypesRequest) loadingProductTypes = false; }
        }

        private void ResetProductTypes(object sender, EventArgs args)
        {
            ++productTypesRequest;
            loadingProductTypes = false;
            var selected = productType.SelectedIndex >= 0;
            productTypes = null;
            SetProductTypeItems(Enumerable.Empty<string>());
            if (selected) productType.Text = "";
            productTypeInfo.Text = "展开下拉框获取产品类别";
            ClearGeneratedNotice();
        }

        private void SetProductTypeItems(IEnumerable<string> codes)
        {
            var current = productType.Text;
            updatingProductTypes = true;
            try
            {
                productType.Items.Clear();
                productType.Items.AddRange(codes.Cast<object>().ToArray());
                productType.Text = current;
            }
            finally { updatingProductTypes = false; }
        }

        private void ShowProductTypeInfo()
        {
            if (productTypes == null) return;
            Dictionary<string, object> option;
            if (productTypes.TryGetValue(productType.Text.Trim(), out option))
                productTypeInfo.Text = PushRun.Read(option, "endpointName") + " · " + PushRun.Read(option, "protocol") + " · " + PushRun.Read(option, "targetPath");
            else productTypeInfo.Text = productTypes.Count == 0 ? "当前调用方暂无可用产品类别" : "请选择产品类别";
        }

        private void SelectRepositoryFiles()
        {
            try
            {
                using (var dialog = new RepositoryPicker(Address(platform.Text, false), callerId.Text.Trim(),
                    Required(productType.Text, "产品类别")))
                {
                    if (dialog.ShowDialog(this) != DialogResult.OK) return;
                    generatedNotice = dialog.Notice;
                    xmlFile.Text = "已生成任务单，包含 " + dialog.FileCount + " 个文件";
                }
            }
            catch (Exception error) { MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Warning); }
        }

        private void ClearGeneratedNotice()
        {
            ClearManualNotice();
            if (generatedNotice == null) return;
            generatedNotice = null;
            xmlFile.Clear();
        }

        private void ClearManualNotice()
        {
            manualNotice = null;
            productBox.Text = "从本机选择文件夹";
        }

        private async Task PreviewNotice()
        {
            try
            {
                var request = CurrentNotice(CancellationToken.None);
                var manual = request == manualNotice;
                var xml = await request;
                if (IsDisposed || (manual && request != manualNotice)) return;
                using (var preview = new Form { Text = "任务通知单 XML", StartPosition = FormStartPosition.CenterParent,
                    ClientSize = new Size(720, 480), ShowInTaskbar = false })
                {
                    preview.Controls.Add(new TextBox { Dock = DockStyle.Fill, Multiline = true, ReadOnly = true,
                        ScrollBars = ScrollBars.Vertical, Text = xml, AccessibleName = "任务通知单 XML" });
                    var close = new Button { Text = "关闭", Dock = DockStyle.Bottom, DialogResult = DialogResult.Cancel };
                    preview.Controls.Add(close);
                    preview.CancelButton = close;
                    preview.ShowDialog(this);
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed) MessageBox.Show(this, error.Message, "查看任务单 XML", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        internal Task<string> CurrentNotice(CancellationToken cancelled)
        {
            if (generatedNotice != null) return Task.FromResult(generatedNotice);
            if (xmlFile.Text.Length != 0) return Task.FromResult(PushRun.ReadNotice(xmlFile.Text));
            var type = Required(productType.Text, "产品类别");
            var folders = FolderRows();
            if (manualNotice == null || manualNotice.IsFaulted || manualNotice.IsCanceled)
                manualNotice = PushRun.CreateFolderNotice(Address(platform.Text, false), callerId.Text.Trim(), type, folders, cancelled);
            return manualNotice;
        }

        private void SaveNotice()
        {
            try
            {
                using (var dialog = new SaveFileDialog { Filter = "XML 文件 (*.xml)|*.xml", FileName = "task-notice.xml", DefaultExt = "xml" })
                    if (dialog.ShowDialog(this) == DialogResult.OK)
                        PushRun.SaveNotice(dialog.FileName, generatedNotice);
            }
            catch (Exception error) { MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Warning); }
        }

        private async Task AddProductFolder()
        {
            var selected = BrowseFolder("请选择本机源文件夹内要推送的文件夹。", localRoot.Text);
            if (selected == null) return;
            try
            {
                AddLocalFolder(selected);
                if (string.IsNullOrWhiteSpace(productType.Text)) return;
                var request = CurrentNotice(CancellationToken.None);
                productBox.Text = "从本机选择文件夹（正在读取文件清单…）";
                try
                {
                    await request;
                    if (!IsDisposed && manualNotice == request)
                        productBox.Text = "从本机选择文件夹（文件清单已生成）";
                }
                catch
                {
                    if (IsDisposed || manualNotice != request) return;
                    ClearManualNotice();
                    throw;
                }
            }
            catch (Exception error)
            {
                if (!IsDisposed) MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        }

        internal void AddLocalFolder(string selected)
        {
            var relative = RelativeProductPath(localRoot.Text, selected);
            var index = products.Rows.Add(relative);
            products.CurrentCell = products.Rows[index].Cells[0];
            products.Focus();
        }

        internal static string RelativeProductPath(string root, string product)
        {
            var separator = Path.DirectorySeparatorChar;
            var source = Path.GetFullPath(root).TrimEnd(separator);
            var prefix = source + separator;
            var folder = Path.GetFullPath(product).TrimEnd(separator);
            if (folder.Equals(source, StringComparison.OrdinalIgnoreCase)) return ".";
            if (!folder.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                throw new ArgumentException("请选择本机源文件夹内的文件夹。");
            return folder.Substring(prefix.Length).Replace(separator, '/');
        }

        private async void Start(object sender, EventArgs args)
        {
            log.Clear();
            try
            {
                var pull = IsPull;
                var ask = pull || receive.Checked ? Address(feedback.Text, true) : null;
                var complete = pull || receive.Checked ? Address(completion.Text, true) : null;
                start.Enabled = mode.Enabled = false;
                stop.Enabled = true;
                using (closing = new CancellationTokenSource())
                {
                    var progress = new Progress<string>(Append);
                    if (pull)
                        await new PullRun(progress).Execute(ask, complete, Timeout.Infinite, closing.Token);
                    else
                    {
                        var address = Address(platform.Text, false);
                        var caller = callerId.Text.Trim();
                        var request = CurrentNotice(closing.Token);
                        var xml = await request;
                        if (manualNotice == request) ClearManualNotice();
                        await new PushRun(xml, progress).Execute(address, caller, ask, complete, (int)seconds.Value, closing.Token);
                    }
                }
            }
            catch (OperationCanceledException) { Append("已停止联调。"); }
            catch (Exception error) { Append("测试未通过：" + error.Message); }
            finally
            {
                closing = null;
                if (!IsDisposed)
                {
                    start.Enabled = mode.Enabled = true;
                    stop.Enabled = false;
                }
            }
        }

        private string[] FolderRows()
        {
            products.EndEdit();
            var folders = new HashSet<string>(StringComparer.Ordinal);
            foreach (DataGridViewRow row in products.Rows)
            {
                if (row.IsNewRow) continue;
                var path = Convert.ToString(row.Cells[0].Value).Replace('\\', '/');
                if (!string.IsNullOrWhiteSpace(path)) folders.Add(path == "." ? "" : path);
            }
            if (folders.Count == 0) throw new ArgumentException("请先选择至少一个文件夹。");
            return folders.ToArray();
        }

        private static Uri Address(string text, bool receiver)
        {
            Uri address;
            if (!Uri.TryCreate(text.Trim(), UriKind.Absolute, out address) ||
                (address.Scheme != "http" && (receiver || address.Scheme != "https")) || string.IsNullOrEmpty(address.Host) ||
                address.UserInfo.Length != 0 || address.Query.Length != 0 || address.Fragment.Length != 0)
                throw new ArgumentException(receiver ? "本机回调必须填写 HTTP 地址。" : "请填写有效的 HTTP(S) 平台地址。");
            return address;
        }

        private static string Required(string text, string name)
        {
            if (string.IsNullOrWhiteSpace(text)) throw new ArgumentException("请填写" + name + "。");
            return text.Trim();
        }

        private void Append(string text)
        {
            if (!IsDisposed) log.AppendText(DateTime.Now.ToString("HH:mm:ss") + "  " + text + Environment.NewLine);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            base.OnFormClosing(e);
            if (!e.Cancel && closing != null) closing.Cancel();
        }

        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new PushForm());
        }
    }
}
