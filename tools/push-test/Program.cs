using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;
using System.Xml.Linq;

namespace PushTest
{
    internal sealed class PushForm : Form
    {
        private readonly TextBox platform = new TextBox { Text = "http://127.0.0.1:8080", MaxLength = 1024 };
        private readonly ComboBox mode = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList };
        private readonly TextBox callerId = new TextBox { MaxLength = 100 };
        private readonly TextBox localRoot = new TextBox { ReadOnly = true };
        private readonly TextBox productType = new TextBox { MaxLength = 100 };
        private readonly TextBox xmlFile = new TextBox { ReadOnly = true, AccessibleName = "已选择的任务通知单" };
        private readonly GroupBox productBox = new GroupBox { Text = "手工填写产品", Height = 172, Dock = DockStyle.Top, Padding = new Padding(8), Margin = new Padding(3, 9, 3, 3) };
        private readonly NumericUpDown seconds = new NumericUpDown { Minimum = 1, Maximum = 86400, Value = 120 };
        private readonly CheckBox receive = new CheckBox { Text = "由本工具签收回调", Checked = true, AutoSize = true };
        private readonly TextBox feedback = new TextBox { Text = PushRun.DefaultFeedback, MaxLength = 1024 };
        private readonly TextBox completion = new TextBox { Text = PushRun.DefaultCompletion, MaxLength = 1024 };
        private readonly DataGridView products = new DataGridView();
        private readonly Button start = new Button { Text = "发起推送", AutoSize = true, Padding = new Padding(12, 2, 12, 2) };
        private readonly Button stop = new Button { Text = "停止联调", AutoSize = true, Enabled = false };
        private readonly TextBox log = new TextBox { Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical, Dock = DockStyle.Fill };
        private CancellationTokenSource closing;
        private bool localPlatform = true;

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

            var inputs = new TableLayoutPanel { Dock = DockStyle.Top, AutoSize = true, ColumnCount = 4, RowCount = 8 };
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
                    if (dialog.ShowDialog(this) == DialogResult.OK) xmlFile.Text = dialog.FileName;
            };
            clearXml.Click += delegate { xmlFile.Clear(); };
            var browse = new Button { Text = "浏览…", AutoSize = true, AccessibleName = "浏览本机源文件夹" };
            var folderRow = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, RowCount = 1, Margin = Padding.Empty };
            folderRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            folderRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            localRoot.AccessibleName = "本机源文件夹路径";
            localRoot.Dock = DockStyle.Fill;
            folderRow.Controls.Add(localRoot, 0, 0);
            folderRow.Controls.Add(browse, 1, 0);
            Field(inputs, "产品类别", productType, 0, 4);
            Field(inputs, "本机源文件夹", folderRow, 2, 4);
            xmlFile.TextChanged += delegate
            {
                var manual = xmlFile.Text.Length == 0;
                productType.Enabled = folderRow.Enabled = productBox.Enabled = manual;
                clearXml.Enabled = !manual;
            };
            receive.Anchor = AnchorStyles.Left;
            inputs.Controls.Add(receive, 0, 5);
            inputs.SetColumnSpan(receive, 4);
            Field(inputs, "doAsk 地址", feedback, 0, 6, 3);
            Field(inputs, "doComplete 地址", completion, 0, 7, 3);
            receive.CheckedChanged += delegate { feedback.Enabled = completion.Enabled = IsPull || receive.Checked; };
            layout.Controls.Add(inputs, 0, 2);

            var productLayout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2 };
            productLayout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            productLayout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            var addFolder = new Button { Text = "选择产品目录…", AutoSize = true, Enabled = false, Anchor = AnchorStyles.Left };
            browse.Click += delegate
            {
                var selected = BrowseFolder("请选择与平台源根引用对应的本机文件夹。", localRoot.Text);
                if (selected == null) return;
                localRoot.Text = selected;
                addFolder.Enabled = true;
            };
            addFolder.Click += delegate { AddProductFolder(); };
            products.Dock = DockStyle.Fill;
            products.BackgroundColor = SystemColors.Window;
            products.RowHeadersWidth = 28;
            products.AutoSizeColumnsMode = DataGridViewAutoSizeColumnsMode.Fill;
            products.SelectionMode = DataGridViewSelectionMode.CellSelect;
            products.AccessibleName = "推送产品列表";
            products.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "产品 ID", MaxInputLength = 36, FillWeight = 34 });
            products.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "产品名称", MaxInputLength = 200, FillWeight = 24 });
            products.Columns.Add(new DataGridViewTextBoxColumn { HeaderText = "源根下的产品目录", MaxInputLength = 1000, FillWeight = 42 });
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
                    if (row >= 2 && row <= 5) control.Visible = !pull;
                }
                productBox.Visible = !pull;
                openPullConfig.Visible = pull;
                feedback.Enabled = completion.Enabled = pull || receive.Checked;
                start.Text = pull ? "开始接收拉取回调" : "发起推送";
                intro.Text = pull ? "开始接收后，在平台手动扫描。请保持监听，直到收到完成回调。"
                    : "导入调度 XML，或填写产品类别和产品目录生成任务通知单。";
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

        private void AddProductFolder()
        {
            var selected = BrowseFolder("请选择本机源文件夹下的产品子目录。", localRoot.Text);
            if (selected == null) return;
            string relative;
            try { relative = RelativeProductPath(localRoot.Text, selected); }
            catch (ArgumentException error)
            {
                MessageBox.Show(this, error.Message, Text, MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return;
            }
            var name = Path.GetFileName(selected.TrimEnd(Path.DirectorySeparatorChar));
            var id = ValidProductId(name) ? name : Guid.NewGuid().ToString("D");
            var index = products.Rows.Add(id, name, relative);
            products.CurrentCell = products.Rows[index].Cells[1];
            products.Focus();
        }

        internal static string RelativeProductPath(string root, string product)
        {
            var separator = Path.DirectorySeparatorChar;
            var prefix = Path.GetFullPath(root).TrimEnd(separator) + separator;
            var folder = Path.GetFullPath(product).TrimEnd(separator);
            if (!folder.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                throw new ArgumentException("请选择本机源文件夹下的产品子目录。");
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
                        var request = xmlFile.Text.Length == 0
                            ? PushRun.CreateNotice(Required(productType.Text, "产品类别"), ProductRows())
                            : PushRun.ReadNotice(xmlFile.Text);
                        await new PushRun(request, progress).Execute(address, callerId.Text.Trim(), ask, complete, (int)seconds.Value, closing.Token);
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

        private XElement[] ProductRows()
        {
            products.EndEdit();
            var rows = new List<XElement>();
            foreach (DataGridViewRow row in products.Rows)
            {
                if (row.IsNewRow) continue;
                var id = Convert.ToString(row.Cells[0].Value);
                var name = Convert.ToString(row.Cells[1].Value);
                var path = Convert.ToString(row.Cells[2].Value);
                if (new[] { id, name, path }.All(string.IsNullOrWhiteSpace)) continue;
                id = Required(id, "产品 ID");
                if (!ValidProductId(id)) throw new ArgumentException("产品 ID 须为 32 个字符或带连字符的 UUID。");
                if (string.IsNullOrWhiteSpace(path)) throw new ArgumentException("请填写产品目录。");
                rows.Add(new XElement("product", new XElement("productId", id),
                    new XElement("productName", Required(name, "产品名称")), new XElement("productPath", path)));
            }
            if (rows.Count == 0) throw new ArgumentException("至少填写一行产品 ID 和产品目录。");
            return rows.ToArray();
        }

        private static bool ValidProductId(string value)
        {
            return Regex.IsMatch(value, "^[A-Za-z0-9][A-Za-z0-9._-]{31}$|^[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$");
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
