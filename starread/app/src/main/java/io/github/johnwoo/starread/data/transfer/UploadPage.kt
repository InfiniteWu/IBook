package io.github.johnwoo.starread.data.transfer

/**
 * 局域网传书上传页:纯静态单文件,无外部资源、无 JS 框架。
 * 通过 PUT /upload/<文件名> 直传原始字节,逐文件串行上传并显示进度。
 * 注意:内容中不得出现 $ 字符(Kotlin 原生字符串模板符)。
 */
internal const val UPLOAD_PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>星阅 · 局域网传书</title>
<style>
  :root { color-scheme: light; }
  * { box-sizing: border-box; margin: 0; }
  body { font-family: system-ui, -apple-system, "PingFang SC", "Noto Sans CJK SC", sans-serif;
         background: #f6f5f0; color: #302d26; min-height: 100vh; display: flex; flex-direction: column; }
  header { padding: 20px 16px 8px; text-align: center; }
  header h1 { font-size: 20px; font-weight: 600; }
  header p { font-size: 13px; color: #7a7466; margin-top: 6px; }
  main { flex: 1; padding: 12px 16px; width: 100%; max-width: 560px; margin: 0 auto; }
  #drop { border: 2px dashed #b9b2a2; border-radius: 14px; background: #fffdf7;
          padding: 36px 16px; text-align: center; cursor: pointer; transition: .15s; }
  #drop.over { border-color: #3f51b5; background: #eef0fb; }
  #drop b { color: #3f51b5; }
  #drop span { display: block; font-size: 13px; color: #7a7466; margin-top: 8px; }
  #pick { display: none; }
  ul { list-style: none; margin-top: 14px; }
  li { background: #fffdf7; border-radius: 10px; padding: 10px 12px; margin-bottom: 8px;
       font-size: 14px; box-shadow: 0 1px 2px rgba(0,0,0,.05); }
  li .st { float: right; font-size: 13px; color: #7a7466; }
  li.ok .st { color: #2e7d32; }
  li.err .st { color: #c62828; }
  footer { text-align: center; font-size: 12px; color: #9a948a; padding: 14px 16px 22px; }
</style>
</head>
<body>
<header>
  <h1>星阅 · 局域网传书</h1>
  <p>把 TXT / EPUB 拖进来,自动导入手机书架</p>
</header>
<main>
  <div id="drop">
    <b>点击选择</b> 或拖拽文件到这里
    <span>支持 .txt / .epub,单本最大 128MB</span>
  </div>
  <input id="pick" type="file" accept=".txt,.epub" multiple>
  <ul id="list"></ul>
</main>
<footer>本服务仅在当前局域网可用 · 书籍导入应用书架后可关闭本页面</footer>
<script>
(function () {
  var drop = document.getElementById("drop");
  var pick = document.getElementById("pick");
  var list = document.getElementById("list");
  // 访问令牌:由 ?t= 带入(见服务端 start() 生成的 URL),PUT 时原样回传
  var token = new URLSearchParams(window.location.search).get("t") || "";

  drop.addEventListener("click", function () { pick.click(); });
  pick.addEventListener("change", function () { uploadAll(pick.files); pick.value = ""; });
  ["dragover", "dragenter"].forEach(function (ev) {
    drop.addEventListener(ev, function (e) { e.preventDefault(); drop.classList.add("over"); });
  });
  ["dragleave", "drop"].forEach(function (ev) {
    drop.addEventListener(ev, function (e) { e.preventDefault(); drop.classList.remove("over"); });
  });
  drop.addEventListener("drop", function (e) {
    if (e.dataTransfer && e.dataTransfer.files.length) uploadAll(e.dataTransfer.files);
  });

  function addRow(name) {
    var li = document.createElement("li");
    var st = document.createElement("span");
    st.className = "st";
    st.textContent = "等待中";
    var nm = document.createTextNode(name);
    li.appendChild(nm);
    li.appendChild(st);
    list.insertBefore(li, list.firstChild);
    return { li: li, st: st };
  }

  function uploadAll(files) {
    var queue = Array.prototype.slice.call(files);
    (function next() {
      if (!queue.length) return;
      var f = queue.shift();
      var row = addRow(f.name);
      var xhr = new XMLHttpRequest();
      xhr.open("PUT", "upload/" + encodeURIComponent(f.name) + (token ? "?t=" + encodeURIComponent(token) : ""), true);
      xhr.upload.onprogress = function (e) {
        if (e.lengthComputable) {
          row.st.textContent = Math.round(e.loaded * 100 / e.total) + "%";
        }
      };
      xhr.onload = function () {
        if (xhr.status === 200) {
          row.li.className = "ok";
          row.st.textContent = "✓ 已导入书架";
        } else if (xhr.status === 403) {
          row.li.className = "err";
          row.st.textContent = "✗ 链接已失效,请重新打开传书地址";
        } else {
          row.li.className = "err";
          row.st.textContent = "✗ 失败(" + xhr.status + ")";
        }
        next();
      };
      xhr.onerror = function () {
        row.li.className = "err";
        row.st.textContent = "✗ 连接失败";
        next();
      };
      xhr.send(f);
    })();
  }
})();
</script>
</body>
</html>
"""