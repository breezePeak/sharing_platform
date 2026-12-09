using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace PushTest
{
    internal sealed class RepositoryPicker : Form
    {
        private readonly Uri platform;
        private readonly string callerId;
        private readonly string type;
        private readonly CancellationTokenSource closing = new CancellationTokenSource();
        private readonly HashSet<string> files = new HashSet<string>(StringComparer.Ordinal);
        private readonly HashSet<string> directories = new HashSet<string>(StringComparer.Ordinal);
        private readonly HashSet<TreeNode> loading = new HashSet<TreeNode>();
        private readonly TreeView tree = new TreeView { Dock = DockStyle.Fill, CheckBoxes = true, HideSelection = false,
            AccessibleName = "平台仓库目录" };
        private readonly Label status = new Label { AutoSize = true };
        private readonly Button confirm = new Button { Text = "生成任务单", AutoSize = true, Enabled = false };
        private string routeVersion;
        private bool routeChanged;
        private bool generating;
        internal string Notice { get; private set; }
        internal int FileCount { get; private set; }

        internal RepositoryPicker(Uri platform, string callerId, string type)
        {
            this.platform = platform; this.callerId = callerId; this.type = type;
            Text = "从平台仓库选文件或文件夹";
            StartPosition = FormStartPosition.CenterParent;
            ClientSize = new Size(680, 475);
            MinimumSize = new Size(460, 320);
            var layout = new TableLayoutPanel { Dock = DockStyle.Fill, Padding = new Padding(12), ColumnCount = 1, RowCount = 3 };
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.Controls.Add(status, 0, 0);
            layout.Controls.Add(tree, 0, 1);
            var cancel = new Button { Text = "取消", AutoSize = true, DialogResult = DialogResult.Cancel };
            var actions = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft };
            actions.Controls.AddRange(new Control[] { cancel, confirm });
            layout.Controls.Add(actions, 0, 2);
            Controls.Add(layout);
            CancelButton = cancel;
            AcceptButton = confirm;

            var root = DirectoryNode("仓库根目录", "");
            tree.Nodes.Add(root);
            tree.BeforeCheck += delegate(object sender, TreeViewCancelEventArgs args)
            {
                args.Cancel = routeChanged || generating || args.Node.Tag == null;
            };
            tree.AfterCheck += delegate(object sender, TreeViewEventArgs args)
            {
                var selection = Equals(args.Node.Tag, "DIRECTORY") ? directories : files;
                if (args.Node.Checked) selection.Add(args.Node.Name);
                else selection.Remove(args.Node.Name);
                UpdateStatus();
            };
            tree.AfterExpand += async delegate(object sender, TreeViewEventArgs args) { await LoadDirectory(args.Node); };
            Shown += delegate { root.Expand(); };
            confirm.Click += async delegate { await GenerateNotice(); };
            UpdateStatus();
        }

        private static TreeNode DirectoryNode(string label, string path)
        {
            var node = new TreeNode(label) { Name = path, Tag = "DIRECTORY" };
            node.Nodes.Add(new TreeNode("正在读取…"));
            return node;
        }

        private async Task<Dictionary<string, object>[]> ReadEntries(string directory, bool recursive)
        {
            var token = closing.Token;
            var result = await PushRun.BrowseRepository(platform, callerId, type, directory, token, recursive);
            token.ThrowIfCancellationRequested();
            string version;
            var rows = PushRun.RepositoryEntries(result, directory, recursive, out version);
            if (routeChanged || (routeVersion != null && routeVersion != version))
            {
                routeChanged = true;
                throw new InvalidOperationException("仓库路由已变更，请关闭窗口后重新选择。");
            }
            routeVersion = version;
            return rows;
        }

        private async Task LoadDirectory(TreeNode node)
        {
            if (routeChanged || generating || node.Nodes.Count != 1 || node.Nodes[0].Tag != null || !loading.Add(node)) return;
            UpdateStatus();
            string message = null;
            try
            {
                var entries = await ReadEntries(node.Name, false);
                var children = entries.OrderBy(entry => PushRun.Read(entry, "type") != "DIRECTORY").Select(entry =>
                {
                    var path = PushRun.Read(entry, "path");
                    var name = path.Substring(path.LastIndexOf('/') + 1);
                    return PushRun.Read(entry, "type") == "DIRECTORY" ? DirectoryNode(name, path) : new TreeNode(name) { Name = path, Tag = "FILE" };
                });
                var nodes = children.ToArray();
                node.Nodes.Clear();
                node.Nodes.AddRange(nodes);
            }
            catch (Exception error)
            {
                if (closing.IsCancellationRequested) return;
                node.Nodes[0].Text = "收起后重新展开以重试";
                message = "读取失败。 " + error.Message;
            }
            finally
            {
                loading.Remove(node);
                if (!closing.IsCancellationRequested) UpdateStatus(message);
            }
        }

        private async Task GenerateNotice()
        {
            generating = true;
            tree.Enabled = false;
            UpdateStatus();
            string message = null;
            try
            {
                var paths = new HashSet<string>(files, StringComparer.Ordinal);
                foreach (var folder in directories)
                {
                    if (directories.Any(parent => parent != folder && (parent.Length == 0 || folder.StartsWith(parent + "/", StringComparison.Ordinal))))
                        continue;
                    var entries = await ReadEntries(folder, true);
                    paths.UnionWith(entries.Where(entry => PushRun.Read(entry, "type") == "FILE").Select(entry => PushRun.Read(entry, "path")));
                }
                if (paths.Count == 0) throw new ArgumentException("所选文件夹没有可推送的文件。");
                Notice = PushRun.CreateSelectedNotice(type, routeVersion, paths);
                FileCount = paths.Count;
                DialogResult = DialogResult.OK;
            }
            catch (Exception error) { message = error.Message; }
            finally
            {
                if (!closing.IsCancellationRequested)
                {
                    generating = false;
                    tree.Enabled = true;
                    UpdateStatus(message);
                }
            }
        }

        private void UpdateStatus(string message = null)
        {
            status.Text = "已勾选 " + files.Count + " 个文件、" + directories.Count + " 个文件夹。 " + (routeChanged
                ? "仓库路由已变更，请关闭窗口后重新选择。" : message ?? (generating ? "正在读取所选文件夹…"
                    : loading.Count > 0 ? "正在读取目录…" : "勾选文件夹会包含各级子目录中的文件。"));
            confirm.Enabled = !routeChanged && routeVersion != null && !generating && loading.Count == 0
                && (files.Count != 0 || directories.Count != 0);
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            base.OnFormClosing(e);
            if (!e.Cancel) closing.Cancel();
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) closing.Dispose();
            base.Dispose(disposing);
        }
    }
}
