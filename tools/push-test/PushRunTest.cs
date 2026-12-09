using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using System.Xml.Linq;

namespace PushTest
{
    internal static class PushRunTest
    {
        private sealed class Log : List<string>, IProgress<string>
        {
            public void Report(string text) { lock (this) Add(text); }
        }

        [STAThread]
        private static void Main(string[] args)
        {
            try { RunTests(args); }
            catch (Exception error)
            {
                Console.Error.WriteLine(error.GetType().FullName + ": " + error.Message);
                for (var cause = error.InnerException; cause != null; cause = cause.InnerException)
                    Console.Error.WriteLine(cause.GetType().FullName + ": " + cause.Message);
                Console.Error.WriteLine(error.StackTrace);
                Environment.ExitCode = 1;
            }
        }

        private static void RunTests(string[] args)
        {
            CheckProductPaths();
            CheckCallbackDefaults();
            CheckProductTypeDiscovery();
            var manual = CheckNoticePreview();
            if (args.Length == 1)
            {
                var original = PushRun.ReadNotice(args[0]);
                Require(original == File.ReadAllText(args[0]), "The imported file was changed.");
                new PushRun(original, new Log());
            }
            CheckRun(false, false).GetAwaiter().GetResult();
            CheckRun(true, false).GetAwaiter().GetResult();
            CheckRun(true, true).GetAwaiter().GetResult();
            CheckRun(true, false, true).GetAwaiter().GetResult();
            CheckRun(true, true, true).GetAwaiter().GetResult();
            CheckRun(true, false, false, true).GetAwaiter().GetResult();
            var selected = CheckRepositorySelection().GetAwaiter().GetResult();
            CheckRun(true, false, selectedNotice: selected).GetAwaiter().GetResult();
            CheckRun(true, false, selectedNotice: CheckRepositoryPicker()).GetAwaiter().GetResult();
            CheckRun(true, false, selectedNotice: manual).GetAwaiter().GetResult();
            CheckPullCallbacks().GetAwaiter().GetResult();
            Console.WriteLine("PASS: caller-scoped product type dropdown, file-only XML from folder selection, single submission without polling, HTTP 204, rejection, callback timeout, replay and pull manifests.");
        }

        private static IEnumerable<Control> ControlsUnder(Control root)
        {
            foreach (Control child in root.Controls)
            {
                yield return child;
                foreach (var descendant in ControlsUnder(child)) yield return descendant;
            }
        }

        private static string CheckNoticePreview()
        {
            var previousContext = SynchronizationContext.Current;
            var saved = Path.GetTempFileName();
            try
            {
                using (var platform = new HttpListener())
                using (var form = new PushForm())
                {
                    var address = new Uri("http://127.0.0.1:" + FreePort());
                    platform.Prefixes.Add(address.AbsoluteUri);
                    platform.Start();
                    var responses = Task.Run(async () =>
                    {
                        foreach (var folder in new[] { "pending/product", "pending/replacement" })
                        {
                            var browse = await platform.GetContextAsync();
                            Require(RepositoryRequestPath(browse) == folder && browse.Request.QueryString["recursive"] == "true",
                                "The manually chosen local path must be sent as a recursive repository query.");
                            Reply(browse, 200, new { routeVersion = "web-8", entries = new[] {
                                new { path = folder + "/top.bin", type = "FILE" }, new { path = folder + "/sub", type = "DIRECTORY" },
                                new { path = folder + "/sub/leaf.bin", type = "FILE" }, new { path = folder + "/empty", type = "DIRECTORY" } } });
                        }
                    });
                    var controls = ControlsUnder(form).ToArray();
                    var view = controls.OfType<Button>().Single(button => button.Text == "查看任务单 XML…");
                    var products = controls.OfType<DataGridView>().Single();
                    controls.OfType<TextBox>().Single(box => box.AccessibleName == "平台地址").Text = address.AbsoluteUri;
                    controls.OfType<ComboBox>().Single(box => box.AccessibleName == "产品类别").Text = "P6D-01";
                    controls.OfType<TextBox>().Single(box => box.AccessibleName == "本机源文件夹路径").Text = @"C:\share\source";
                    form.AddLocalFolder(@"C:\share\source\pending\product");
                    var manualTask = form.CurrentNotice(CancellationToken.None);
                    var manual = manualTask.GetAwaiter().GetResult();
                    Require(view.Enabled && form.CurrentNotice(CancellationToken.None) == manualTask, "Preview and submit must share the manual XML.");
                    var xml = XDocument.Parse(manual);
                    Require(xml.Descendants("routeVersion").Single().Value == "web-8" && xml.Descendants("productPath").Single().Value == "."
                        && xml.Descendants("file").Select(file => file.Value).SequenceEqual(new[] { "pending/product/sub/leaf.bin", "pending/product/top.bin" }),
                        "A local folder must produce a versioned file list with files only, including nested paths.");
                    products.Rows[0].Cells[0].Value = "pending/replacement";
                    var edited = form.CurrentNotice(CancellationToken.None).GetAwaiter().GetResult();
                    Require(edited != manual && edited.Contains("<file>pending/replacement/sub/leaf.bin</file>"), "Editing must refresh the manual XML.");
                    responses.GetAwaiter().GetResult();

                    var imported = manual.Replace("<productList>", Environment.NewLine + "  <productList>");
                    PushRun.SaveNotice(saved, imported);
                    controls.OfType<TextBox>().Single(box => box.AccessibleName == "已选择的任务通知单").Text = saved;
                    Require(view.Enabled && form.CurrentNotice(CancellationToken.None).GetAwaiter().GetResult() == imported,
                        "Imported XML must be viewable with its original text.");
                    return manual;
                }
            }
            finally
            {
                SynchronizationContext.SetSynchronizationContext(previousContext);
                File.Delete(saved);
            }
        }

        private static void CheckCallbackDefaults()
        {
            var previousContext = SynchronizationContext.Current;
            try
            {
                using (var form = new PushForm())
                {
                    var receive = ControlsUnder(form).OfType<CheckBox>().Single();
                    var address = ControlsUnder(form).OfType<TextBox>().Single(box => box.AccessibleName == "平台地址");
                    Require(receive.Checked, "Local platform should start with callback receipt enabled.");
                    Require(ControlsUnder(form).OfType<TextBox>().Any(box => box.Text == PushRun.DefaultFeedback) &&
                        ControlsUnder(form).OfType<TextBox>().Any(box => box.Text == PushRun.DefaultCompletion),
                        "The form must show both scheduler callback addresses.");
                    receive.Checked = false;
                    address.Text = "http://127.0.0.1:8090";
                    Require(!receive.Checked, "An explicit callback choice must be preserved on the same kind of platform.");
                    address.Text = "http://platform.example";
                    Require(!receive.Checked, "A remote platform should not default to a local callback listener.");
                    address.Text = "http://localhost:8080";
                    Require(receive.Checked, "Returning to a local platform should restore the local default.");
                    receive.Checked = false;
                    ControlsUnder(form).OfType<ComboBox>().Single(box => box.AccessibleName == "联调模式").SelectedIndex = 1;
                    Require(ControlsUnder(form).OfType<Button>().Any(button => button.Text == "开始接收拉取回调"),
                        "Pull mode must expose a receiver-only start action.");
                    Require(ControlsUnder(form).OfType<TextBox>().Single(box => box.Text == PushRun.DefaultFeedback).Enabled,
                        "Pull callbacks must be enabled regardless of the push checkbox.");
                }
            }
            finally { SynchronizationContext.SetSynchronizationContext(previousContext); }
        }

        private static void CheckProductTypeDiscovery()
        {
            var previousContext = SynchronizationContext.Current;
            try
            {
                using (var platform = new HttpListener())
                using (var form = new PushForm())
                {
                    var address = new Uri("http://127.0.0.1:" + FreePort());
                    platform.Prefixes.Add(address.AbsoluteUri);
                    platform.Start();
                    var responses = Task.Run(async () =>
                    {
                        foreach (var caller in new[] { "first", "second" })
                        {
                            var browse = await platform.GetContextAsync();
                            Require(browse.Request.HttpMethod == "GET" && browse.Request.Url.AbsolutePath == "/api/transfers/push-product-types"
                                && browse.Request.Headers["X-Caller-Id"] == caller, "Product types must be loaded for the current caller.");
                            Reply(browse, 200, new { callerId = caller, productTypes = new[] {
                                new { sourceCode = caller == "first" ? "P6D-01" : "P6D-02", endpointName = "测试连接", protocol = "FTP", targetPath = "/deliver" } } });
                        }
                    });
                    var controls = ControlsUnder(form).ToArray();
                    var types = controls.OfType<ComboBox>().Single(box => box.AccessibleName == "产品类别");
                    var callerId = controls.OfType<TextBox>().Single(box => box.AccessibleName == "调用方（选填）");
                    controls.OfType<TextBox>().Single(box => box.AccessibleName == "平台地址").Text = address.AbsoluteUri;
                    callerId.Text = "first";
                    Exception failure = null;
                    form.Shown += async delegate
                    {
                        try
                        {
                            await WaitForPicker(() => types.Items.Contains("P6D-01"));
                            types.SelectedIndex = 0;
                            Require(types.Text == "P6D-01" && controls.OfType<Label>().Any(label => label.Text == "测试连接 · FTP · /deliver"),
                                "The selected item must retain its source code and show its destination summary.");
                            callerId.Text = "second";
                            Require(types.Items.Count == 0 && types.Text.Length == 0, "Changing caller must clear the old choices.");
                            controls.OfType<Button>().Single(button => button.AccessibleName == "刷新产品类别").PerformClick();
                            await WaitForPicker(() => types.Items.Contains("P6D-02"));
                        }
                        catch (Exception error) { failure = error; }
                        finally { form.Close(); }
                    };
                    form.ShowDialog();
                    if (responses.IsFaulted) responses.GetAwaiter().GetResult();
                    if (failure != null) throw failure;
                    responses.GetAwaiter().GetResult();
                }
            }
            finally { SynchronizationContext.SetSynchronizationContext(previousContext); }
        }

        private static async Task CheckPullCallbacks()
        {
            var port = FreePort();
            var ask = new Uri("http://127.0.0.1:" + port + "/restful/cloudyingyong/doAsk");
            var complete = new Uri("http://127.0.0.1:" + port + "/restful/cloudyingyong/doComplete");
            const string manifest = "<result>0</result><rejectrason></rejectrason><pullInfo><fileList><file>"
                + "<path>incoming/a&amp;b.bin</path><sizeBytes>42</sizeBytes></file></fileList></pullInfo>";
            const string delivered = "<status>0</status><ProductList><product><productId>delivery</productId>"
                + "<productPath>https://files.example/pending/delivery/</productPath><status>0</status><reason></reason></product></ProductList>";
            const string rejected = "<result>1</result><rejectrason>UNIT_FAILED</rejectrason><pullInfo><fileList/></pullInfo>";
            var log = new Log();
            using (var stop = new CancellationTokenSource(TimeSpan.FromSeconds(12)))
            {
                var run = new PullRun(log).Execute(ask, complete, Timeout.Infinite, stop.Token);
                if (run.IsCompleted) await run;
                await SendCallback(ask, "ordinary-push", "P6D-01", "<result>0</result>", 404);
                await SendCallback(complete, "pull-one", "PULL", delivered, 204);
                await SendCallback(complete, "pull-one", "PULL", delivered.Replace("delivery/", "other/"), 409);
                await SendCallback(ask, "pull-one", "PULL", rejected, 409);
                await SendCallback(ask, "bad-list", "PULL", manifest.Replace("42", "-1"), 400);
                await SendCallback(ask, "pull-one", "PULL", manifest, 204);
                await SendCallback(ask, "pull-one", "PULL", manifest, 204);
                await SendCallback(ask, "pull-one", "PULL", manifest.Replace("42", "43"), 409);
                await SendCallback(ask, "pull-two", "PULL-WEATHER", rejected, 204);
                await SendCallback(complete, "pull-one", "PULL-WEATHER", delivered, 404);
                await SendCallback(complete, "pull-one", "PULL", delivered, 204);
                await SendCallback(complete, "pull-one", "PULL", delivered, 204);
                await SendCallback(complete, "pull-two", "PULL-WEATHER", delivered, 404);
                stop.Cancel();
                await run;
            }
            Require(log.Count(message => message.Contains("收到回调 doAsk")) == 2, "Pull prechecks must be counted once each.");
            Require(log.Count(message => message.Contains("收到回调 doComplete")) == 1, "Only the matching pull should complete.");
            Require(log.Any(message => message.Contains("incoming/a&b.bin | 42")) &&
                log.Any(message => message.Contains("https://files.example/pending/delivery/")), "Pull file list and landing URL must be visible.");
            Require(log.Last().Contains("拉取成功 1 个，拒绝或失败 1 个"), "Incorrect pull summary.");
        }

        private static void CheckProductPaths()
        {
            Require(PushForm.RelativeProductPath(@"C:\share\source\", @"c:\share\source\today\weather\") == "today/weather",
                "Nested product must use a relative path with forward slashes.");
            Require(PushForm.RelativeProductPath(@"D:\", @"D:\sample") == "sample", "Drive root must be supported.");
            Require(PushForm.RelativeProductPath(@"D:\data", @"D:\data\ product") == " product", "Folder names must be preserved.");
            Require(PushForm.RelativeProductPath(@"C:\share\source", @"C:\share\source") == ".", "The source root itself must be selectable.");
            foreach (var path in new[] { @"C:\share\source-other\sample", @"C:\share\source\..\outside" })
            {
                try { PushForm.RelativeProductPath(@"C:\share\source", path); }
                catch (ArgumentException) { continue; }
                throw new InvalidOperationException("Expected product path to be rejected: " + path);
            }
        }

        private const string ProductId = "e52ffd79-7c58-48c8-a6f5-a9334c0261de";
        private const string DeliveryRoot = "target/P6D-01/test-record/";

        private static async Task<string> CheckRepositorySelection()
        {
            using (var platform = new HttpListener())
            {
                var address = new Uri("http://127.0.0.1:" + FreePort());
                platform.Prefixes.Add(address.AbsoluteUri);
                platform.Start();
                var browse = PushRun.BrowseRepository(address, "native-test", "P6D-01", "目录/a & b", CancellationToken.None);
                var request = await platform.GetContextAsync();
                Require(request.Request.HttpMethod == "GET"
                    && request.Request.Url.AbsolutePath == "/api/transfers/push-source-tree"
                    && request.Request.QueryString["recursive"] == "false"
                    && request.Request.QueryString["sourceCode"] == "P6D-01", "Wrong repository request route.");
                Require(request.Request.Headers["X-Caller-Id"] == "native-test", "Wrong repository caller.");
                Require(RepositoryRequestPath(request) == "目录/a & b", "Wrong repository path encoding.");
                Reply(request, 200, new { routeVersion = "web-7", entries = new[] {
                    new { path = "目录/a & b/文件.bin", type = "FILE", sizeBytes = 10 } } });
                var tree = await browse;
                var file = PushRun.Read(PushRun.Rows(tree, "entries").Single(), "path");
                var notice = PushRun.CreateSelectedNotice("P6D-01", PushRun.Read(tree, "routeVersion"), new[] { file, "a/top.bin" });
                var root = XDocument.Parse(notice).Root;
                Require((string)root.Element("routeVersion") == "web-7", "Task has no route version.");
                var product = root.Element("productList").Elements().Single();
                Require((string)product.Element("productPath") == "." &&
                    product.Element("fileList").Elements("file").Select(entry => entry.Value).SequenceEqual(new[] { "a/top.bin", file }),
                    "Task must contain only the selected paths.");
                var saved = Path.GetTempFileName();
                try
                {
                    PushRun.SaveNotice(saved, notice);
                    Require(PushRun.ReadNotice(saved) == notice, "Saved and imported XML must match the preview.");
                    return PushRun.ReadNotice(saved);
                }
                finally { File.Delete(saved); }
            }
        }

        private static string CheckRepositoryPicker()
        {
            var previousContext = SynchronizationContext.Current;
            try
            {
                using (var platform = new HttpListener())
                {
                    const string folder = "目录 & a";
                    var address = new Uri("http://127.0.0.1:" + FreePort());
                    platform.Prefixes.Add(address.AbsoluteUri);
                    platform.Start();
                    var responses = Task.Run(async () =>
                    {
                        Reply(await platform.GetContextAsync(), 200, new { routeVersion = "web-7", entries = new[] {
                            new { path = folder, type = "DIRECTORY" }, new { path = "top.bin", type = "FILE" },
                            new { path = "unselected.bin", type = "FILE" } } });
                        Reply(await platform.GetContextAsync(), 200, new { routeVersion = "web-7", entries = new[] {
                            new { path = folder + "/sub", type = "DIRECTORY" }, new { path = folder + "/near.bin", type = "FILE" } } });
                        var recursive = await platform.GetContextAsync();
                        Require(RepositoryRequestPath(recursive) == folder && recursive.Request.QueryString["recursive"] == "true",
                            "A checked folder must use the recursive repository API.");
                        Reply(recursive, 503, new { code = "SOURCE_UNAVAILABLE" });
                        recursive = await platform.GetContextAsync();
                        Require(RepositoryRequestPath(recursive) == folder, "Retry must retain the selected folder.");
                        Reply(recursive, 200, new { routeVersion = "web-7", entries = new[] {
                            new { path = folder + "/near.bin", type = "FILE" }, new { path = folder + "/sub", type = "DIRECTORY" },
                            new { path = folder + "/sub/deep.bin", type = "FILE" } } });
                    });
                    using (var picker = new RepositoryPicker(address, "native-test", "P6D-01"))
                    {
                        Exception failure = null;
                        picker.Shown += async delegate
                        {
                            try
                            {
                                var tree = ControlsUnder(picker).OfType<TreeView>().Single();
                                var generate = ControlsUnder(picker).OfType<Button>().Single(button => button.Text == "生成任务单");
                                var status = ControlsUnder(picker).OfType<Label>().Single();
                                var root = tree.Nodes[0];
                                await WaitForPicker(() => root.Nodes.ContainsKey(folder));
                                var dir = root.Nodes[folder];
                                dir.Expand();
                                await WaitForPicker(() => dir.Nodes.ContainsKey(folder + "/sub"));
                                dir.Checked = true;
                                dir.Nodes[folder + "/sub"].Checked = true;
                                dir.Nodes[folder + "/near.bin"].Checked = true;
                                root.Nodes["top.bin"].Checked = true;
                                Require(generate.Enabled, "The selected files and folders must enable task generation.");
                                generate.PerformClick();
                                await WaitForPicker(() => generate.Enabled && status.Text.Contains("SOURCE_UNAVAILABLE"));
                                Require(picker.Notice == null, "A failed folder scan must not produce a partial task.");
                                generate.PerformClick();
                                await WaitForPicker(() => picker.Notice != null);
                            }
                            catch (Exception error) { failure = error; picker.Close(); }
                        };
                        var result = picker.ShowDialog();
                        if (responses.IsFaulted) responses.GetAwaiter().GetResult();
                        if (failure != null) throw failure;
                        Require(result == DialogResult.OK && picker.FileCount == 3, "Expected three unique files from the picker.");
                        responses.GetAwaiter().GetResult();
                        var paths = XDocument.Parse(picker.Notice).Descendants("file").Select(entry => entry.Value);
                        Require(paths.SequenceEqual(new[] { "top.bin", folder + "/near.bin", folder + "/sub/deep.bin" }),
                            "The task must include nested files once and preserve their relative paths.");
                        return picker.Notice;
                    }
                }
            }
            finally { SynchronizationContext.SetSynchronizationContext(previousContext); }
        }

        private static async Task WaitForPicker(Func<bool> ready)
        {
            using (var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5)))
                while (!ready()) await Task.Delay(20, timeout.Token);
        }

        private static string RepositoryRequestPath(HttpListenerContext request)
        {
            var encoded = request.Request.Url.Query.TrimStart('?').Split('&').Single(field => field.StartsWith("path=", StringComparison.Ordinal));
            return Uri.UnescapeDataString(encoded.Substring("path=".Length));
        }

        private static async Task CheckRun(bool ownReceiver, bool rejected, bool missingCallback = false, bool reused = false, string selectedNotice = null)
        {
            using (var platform = new HttpListener())
            {
                var address = new Uri("http://127.0.0.1:" + FreePort());
                var port = FreePort();
                Uri ask = ownReceiver ? new Uri("http://127.0.0.1:" + port + "/doAsk") : null;
                Uri complete = ownReceiver ? new Uri("http://127.0.0.1:" + port + "/doComplete") : null;
                platform.Prefixes.Add(address.AbsoluteUri);
                platform.Start();
                var callerId = ownReceiver ? "native-test" : "";
                var log = new Log();
                var product = new XElement("product", new XElement("productId", ProductId),
                    new XElement("productName", "样例产品&名称"), new XElement("productPath", "source-p1"));
                var request = selectedNotice ?? PushRun.CreateNotice("P6D-01", new[] { product, product });
                var test = SimulatePlatform(platform, request, ask, complete, rejected, missingCallback, reused, callerId);
                try
                {
                    await new PushRun(request, log).Execute(address, callerId, ask, complete, missingCallback ? 3 : 12, CancellationToken.None);
                    Require(!missingCallback, "Expected a callback timeout.");
                }
                catch (InvalidOperationException error)
                {
                    var callback = rejected ? "doAsk" : "doComplete";
                    Require(missingCallback && error.Message.Contains("等待超时，未收到 " + callback), error.ToString());
                }
                await test;
                var unexpected = platform.GetContextAsync();
                Require(await Task.WhenAny(unexpected, Task.Delay(75)) != unexpected, "Only one request to the platform is allowed.");
                if (!ownReceiver)
                    Require(log.Last().Contains("由配置的接收方签收回调"), "No submission confirmation.");
                else if (!rejected && !missingCallback)
                {
                    Require(log.Any(message => message.Contains(DeliveryRoot)), "No delivery path.");
                    Require(log.Last().Contains("推送成功"), "No successful completion.");
                }
                if (rejected && !missingCallback)
                    Require(log.Any(message => message.Contains("预检被拒 / 预检结果")), "No rejection reason.");
                if (ownReceiver && !missingCallback)
                    Require(log.Count(message => message.Contains("收到回调")) == (rejected || reused ? 1 : 2), "Missing callback.");
                if (reused) Require(log.Any(message => message.Contains("任务已存在")), "Missing replay status.");
            }
        }

        private static async Task SimulatePlatform(HttpListener platform, string request, Uri ask, Uri complete, bool rejected,
            bool missingCallback, bool reused, string callerId)
        {
            var submit = await platform.GetContextAsync();
            Require((submit.Request.Headers["X-Caller-Id"] ?? "") == callerId && submit.Request.Headers["Authorization"] == null,
                "Wrong caller headers.");
            Require(submit.Request.HttpMethod == "POST" && submit.Request.Url.AbsolutePath == "/api/transfers/tasks", "Wrong task API.");
            Require(submit.Request.ContentType.StartsWith("application/xml"), "The task must be sent as XML.");
            string payload;
            using (var body = new StreamReader(submit.Request.InputStream)) payload = await body.ReadToEndAsync();
            Require(payload == request, "The submitted bytes do not match the notice.");
            var root = XDocument.Parse(payload).Root;
            var taskId = (string)root.Element("taskId");
            Require(taskId.StartsWith("push-test-") && (string)root.Element("type") == "P6D-01", "Wrong task fields.");
            var selected = root.Element("routeVersion") != null;
            var productCount = selected ? 1 : 2;
            var expectedFields = selected ? new[] { "taskId", "type", "fileCount", "createTime", "routeVersion", "productList" }
                : new[] { "taskId", "type", "fileCount", "createTime", "productList" };
            Require(root.Elements().Select(element => element.Name.LocalName).SequenceEqual(expectedFields), "Unexpected task fields.");
            var products = root.Element("productList").Elements("product").ToArray();
            Require((int)root.Element("fileCount") == productCount && products.Length == productCount, "Wrong package count.");
            var productId = (string)products[0].Element("productId");
            submit.Response.StatusCode = reused ? 200 : 202;
            submit.Response.RedirectLocation = "/api/transfers/tasks/test-record";
            submit.Response.Close();

            if (ask == null || (missingCallback && rejected)) return;
            if (!reused)
            {
                var feedback = "<result>" + (rejected ? "1" : "0") + "</result><rejectrason>预检结果</rejectrason>";
                await SendCallback(ask, taskId, "wrong-type", feedback, 404);
                await SendCallback(ask, taskId, "P6D-01", feedback, 204);
            }
            if (rejected || missingCallback) return;
            var product = "<product><productId>" + productId + "</productId><productName>样例产品</productName><productPath>"
                + DeliveryRoot + productId + "</productPath></product>";
            await SendCallback(complete, taskId, "P6D-01", "<status>0</status><ProductList>"
                + (selected ? product : product + product) + "</ProductList>", 204);
        }

        private static async Task SendCallback(Uri callback, string taskId, string type, string fields, int status)
        {
            var payload = "<root><taskId>" + taskId + "</taskId><type>" + type + "</type>" + fields + "</root>";
            try
            {
                using (var client = new HttpClient { Timeout = TimeSpan.FromSeconds(4) })
                using (var body = new StringContent(payload, Encoding.UTF8, "application/xml"))
                using (var response = await client.PostAsync(callback, body))
                {
                    Require((int)response.StatusCode == status, "Unexpected callback status " + (int)response.StatusCode + ", expected " + status + ".");
                    if (status == 204) Require((await response.Content.ReadAsStringAsync()).Length == 0, "The XML callback must have an empty ACK.");
                }
            }
            catch (Exception error)
            {
                throw new InvalidOperationException("Callback failed for " + taskId + " " + type + " " + callback.AbsolutePath, error);
            }
        }

        private static void Reply(HttpListenerContext context, int status, object body)
        {
            var bytes = Encoding.UTF8.GetBytes(PushRun.Serialize(body));
            context.Response.StatusCode = status;
            context.Response.ContentType = "application/json; charset=utf-8";
            context.Response.ContentLength64 = bytes.Length;
            context.Response.Close(bytes, false);
        }

        private static int FreePort()
        {
            var socket = new TcpListener(IPAddress.Loopback, 0);
            socket.Start();
            try { return ((IPEndPoint)socket.LocalEndpoint).Port; }
            finally { socket.Stop(); }
        }

        private static void Require(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
        }
    }
}
