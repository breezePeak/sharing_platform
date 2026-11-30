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
            if (args.Length == 1)
            {
                var original = PushRun.ReadNotice(args[0]);
                Require(original == File.ReadAllText(args[0]), "The imported file was changed.");
                new PushRun(original, new Log());
            }
            CheckRun(false, false).GetAwaiter().GetResult();
            CheckRun(true, false).GetAwaiter().GetResult();
            CheckRun(true, true).GetAwaiter().GetResult();
            CheckRun(false, false, true).GetAwaiter().GetResult();
            CheckRun(true, false, false, true).GetAwaiter().GetResult();
            CheckPullCallbacks().GetAwaiter().GetResult();
            Console.WriteLine("PASS: push submission, pull manifests, matching completions, HTTP 204, rejection, replay and delivery paths.");
        }

        private static IEnumerable<Control> ControlsUnder(Control root)
        {
            foreach (Control child in root.Controls)
            {
                yield return child;
                foreach (var descendant in ControlsUnder(child)) yield return descendant;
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
                    ControlsUnder(form).OfType<ComboBox>().Single().SelectedIndex = 1;
                    Require(ControlsUnder(form).OfType<Button>().Any(button => button.Text == "开始接收拉取回调"),
                        "Pull mode must expose a receiver-only start action.");
                    Require(ControlsUnder(form).OfType<TextBox>().Single(box => box.Text == PushRun.DefaultFeedback).Enabled,
                        "Pull callbacks must be enabled regardless of the push checkbox.");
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
                await SendCallback(complete, "pull-one", "PULL", delivered, 404);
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
            foreach (var path in new[] { @"C:\share\source", @"C:\share\source-other\sample", @"C:\share\source\..\outside" })
            {
                try { PushForm.RelativeProductPath(@"C:\share\source", path); }
                catch (ArgumentException) { continue; }
                throw new InvalidOperationException("Expected product path to be rejected: " + path);
            }
        }

        private const string ProductId = "e52ffd79-7c58-48c8-a6f5-a9334c0261de";
        private const string Delivery = "target/P6D-01/test-record/" + ProductId;

        private static async Task CheckRun(bool ownReceiver, bool rejected, bool stalled = false, bool reused = false)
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
                var request = PushRun.CreateNotice("P6D-01", new[] { product, product });
                var test = SimulatePlatform(platform, request, ask, complete, rejected, stalled, reused, callerId);
                try
                {
                    await new PushRun(request, log).Execute(address, callerId, ask, complete, 12, CancellationToken.None);
                    Require(!rejected && !stalled, "Expected the unsuccessful task to be reported.");
                }
                catch (InvalidOperationException error)
                {
                    Require(rejected && error.Message.Contains("PRECHECK_FAILED") ||
                        stalled && error.Message.Contains("文件预检已通过") && error.Message.Contains("尚未上传"), error.ToString());
                }
                await test;
                if (!rejected && !stalled)
                {
                    Require(log.Any(message => message.Contains("SUCCEEDED / NOTIFYING")), "No intermediate notification state.");
                    Require(log.Any(message => message.Contains(Delivery)), "No delivery path.");
                    Require(log.Last().Contains("推送成功"), "No successful completion.");
                }
                if (ownReceiver && !reused)
                    Require(log.Count(message => message.Contains("收到回调")) == (rejected ? 1 : 2), "Missing callback.");
                if (reused) Require(log.Any(message => message.Contains("查询原任务")), "Missing replay status.");
            }
        }

        private static async Task SimulatePlatform(HttpListener platform, string request, Uri ask, Uri complete, bool rejected,
            bool stalled, bool reused, string callerId)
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
            Require(root.Elements().Select(element => element.Name.LocalName)
                .SequenceEqual(new[] { "taskId", "type", "fileCount", "createTime", "productList" }), "Unexpected task fields.");
            Require((string)root.Element("fileCount") == "2" &&
                root.Element("productList").Elements("product").Count() == 2, "Wrong package count.");
            submit.Response.StatusCode = reused ? 200 : 202;
            submit.Response.RedirectLocation = "/api/transfers/tasks/test-record";
            submit.Response.Close();

            var precheck = new { id = "precheck-id", stage = "PRECHECK", status = "ACKED" };
            var check = await platform.GetContextAsync();
            Require(check.Request.Url.AbsolutePath == "/api/transfers/tasks/test-record", "Wrong status API.");
            if (stalled)
            {
                Reply(check, 200, new { executionStatus = "WAITING_FEEDBACK", phase = "PRECHECK", uploadedBytes = 0, totalBytes = 1,
                    notifications = new[] { new { id = "precheck-id", stage = "PRECHECK", status = "NEEDS_ATTENTION" } } });
                return;
            }
            if (ask != null && !reused)
            {
                var feedback = "<result>" + (rejected ? "1" : "0") + "</result><rejectrason>预检结果</rejectrason>";
                await SendCallback(ask, taskId, "wrong-type", feedback, 404);
                await SendCallback(ask, taskId, "P6D-01", feedback, 204);
            }
            if (rejected)
            {
                Reply(check, 200, new { executionStatus = "REJECTED", phase = "PRECHECK", errorType = "PRECHECK_FAILED", notifications = new[] { precheck } });
                return;
            }
            Reply(check, 200, new { executionStatus = "RUNNING", phase = "TRANSFERRING", uploadedBytes = 1, totalBytes = 2, notifications = new[] { precheck } });
            var notifying = await platform.GetContextAsync();
            if (complete != null && !reused)
            {
                var product = "<product><productId>" + ProductId + "</productId><productName>样例产品</productName><productPath>"
                    + Delivery + "</productPath><status>0</status><reason></reason></product>";
                await SendCallback(complete, taskId, "P6D-01", "<status>0</status><ProductList>" + product + "</ProductList>", 400);
                await SendCallback(complete, taskId, "P6D-01", "<status>0</status><ProductList>" + product + product + "</ProductList>", 204);
            }
            Reply(notifying, 200, new { executionStatus = "SUCCEEDED", phase = "NOTIFYING", notifications = new[] {
                precheck, new { id = "complete-id", stage = "COMPLETE", status = "SENDING" } } });
            Reply(await platform.GetContextAsync(), 200, new { executionStatus = "SUCCEEDED", phase = "COMPLETE", taskRecordId = "test-record",
                callerId = "caller", canonicalRequest = "{\"sourceCode\":\"P6D-01\",\"targetPath\":\"target\"}",
                products = new[] { new { product_id = ProductId } },
                notifications = new[] { precheck, new { id = "complete-id", stage = "COMPLETE", status = "ACKED" } } });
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
