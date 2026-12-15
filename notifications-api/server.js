const http=require("node:http");
const fs=require("node:fs");
const path=require("node:path");
const crypto=require("node:crypto");

const envFile=path.join(__dirname,".env");
if(fs.existsSync(envFile)){
    for(const line of fs.readFileSync(envFile,"utf8").split(/\r?\n/)){
        const match=line.match(/^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$/);
        if(match&&!Object.hasOwn(process.env,match[1]))process.env[match[1]]=match[2].replace(/^["']|["']$/g,"");
    }
}

const PORT=Number(process.env.PORT)||3000;
const ADMIN_USER=process.env.ADMIN_USER||"admin";
const ADMIN_PASSWORD=process.env.ADMIN_PASSWORD||"";
const DATA_FILE=path.resolve(process.env.DATA_FILE||path.join(__dirname,"data","notifications.json"));
const ADMIN_FILE=path.join(__dirname,"public","index.html");
const APK_FILE=path.join(__dirname,"public","downloads","v1.0.0","messages.apk");
const MAX_BODY=1024*1024;
function ensureStore(){
    fs.mkdirSync(path.dirname(DATA_FILE),{recursive:true});
    if(!fs.existsSync(DATA_FILE))fs.writeFileSync(DATA_FILE,"[]");
}
function readStore(){
    ensureStore();
    try{
        const value=JSON.parse(fs.readFileSync(DATA_FILE,"utf8"));
        return Array.isArray(value)?value:[];
    }catch(error){
        console.error("Could not read notification storage:",error.message);
        return [];
    }
}
function writeStore(items){
    ensureStore();
    const temp=DATA_FILE+"."+process.pid+".tmp";
    fs.writeFileSync(temp,JSON.stringify(items,null,2));
    fs.renameSync(temp,DATA_FILE);
}
function send(res,status,data){
    res.writeHead(status,{"Content-Type":"application/json; charset=utf-8","Cache-Control":"no-store","X-Content-Type-Options":"nosniff"});
    res.end(JSON.stringify(data));
}
function clean(value,max=4000){
    return typeof value==="string"?value.trim().slice(0,max):"";
}
function normalize(input,existing){
    if(!input||typeof input!=="object"||Array.isArray(input))throw new Error("Each notification must be an object.");
    const title=clean(input.title,160);
    const body=clean(input.body,4000);
    if(!title||!body)throw new Error("Every notification needs a title and body.");
    const urgency=["low","normal","high","critical"].includes(input.urgency)?input.urgency:"normal";
    const addedAt=input.added_at&&Number.isFinite(Date.parse(input.added_at))?new Date(input.added_at).toISOString():existing?.added_at||new Date().toISOString();
    return {
        id:existing?.id||clean(input.id,80)||"NTF-"+crypto.randomUUID(),
        type:clean(input.type,40)||"system",
        title,
        body,
        added_at:addedAt,
        urgency,
        data:input.data&&typeof input.data==="object"&&!Array.isArray(input.data)?input.data:{},
        active:typeof input.active==="boolean"?input.active:existing?.active??true
    };
}
function authorized(req,res){
    if(!ADMIN_PASSWORD){
        send(res,503,{success:false,error:"Admin password is not configured. Set ADMIN_USER and ADMIN_PASSWORD."});
        return false;
    }
    const header=req.headers.authorization||"";
    const match=header.match(/^Basic\s+(.+)$/i);
    if(match){
        let decoded="";
        try{decoded=Buffer.from(match[1],"base64").toString("utf8");}catch{}
        const split=decoded.indexOf(":");
        const user=split>=0?decoded.slice(0,split):"";
        const password=split>=0?decoded.slice(split+1):"";
        const a=Buffer.from(user),b=Buffer.from(ADMIN_USER),c=Buffer.from(password),d=Buffer.from(ADMIN_PASSWORD);
        if(a.length===b.length&&c.length===d.length&&crypto.timingSafeEqual(a,b)&&crypto.timingSafeEqual(c,d))return true;
    }
    res.writeHead(401,{"WWW-Authenticate":'Basic realm="Lutan Tech Notifications", charset="UTF-8"',"Cache-Control":"no-store"});
    res.end("Authentication required");
    return false;
}
function readBody(req){
    return new Promise((resolve,reject)=>{
        let raw="",size=0;
        req.on("data",chunk=>{
            size+=chunk.length;
            if(size>MAX_BODY){reject(Object.assign(new Error("Request body is too large."),{status:413}));req.destroy();return;}
            raw+=chunk;
        });
        req.on("end",()=>{
            try{resolve(raw?JSON.parse(raw):{});}catch{reject(Object.assign(new Error("Invalid JSON body."),{status:400}));}
        });
        req.on("error",reject);
    });
}

function readUpdateBody(req){
    return new Promise((resolve,reject)=>{
        const chunks=[];let size=0;
        req.on("data",chunk=>{
            size+=chunk.length;
            if(size>30*1024*1024){reject(Object.assign(new Error("Upload is too large."),{status:413}));req.destroy();return;}
            chunks.push(chunk);
        });
        req.on("end",()=>{
            try{resolve(JSON.parse(Buffer.concat(chunks).toString("utf8")));}catch{reject(Object.assign(new Error("Invalid upload request."),{status:400}));}
        });
        req.on("error",reject);
    });
}
function updateVersion(value){
    const version=clean(value,40);
    if(!/^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$/.test(version)||version.includes(".."))throw Object.assign(new Error("Invalid version."),{status:400});
    return version;
}
function updateRelative(value){
    const relative=clean(value,240).replace(/\\/g,"/");
    if(!relative||relative.startsWith("/")||relative.split("/").some(part=>!part||part==="."||part===".."||!/^[A-Za-z0-9._-]+$/.test(part)))throw Object.assign(new Error("Invalid file path."),{status:400});
    return relative;
}
function updateManifest(){
    const file=path.join(__dirname,"public","updates","manifest.json");
    try{
        const value=JSON.parse(fs.readFileSync(file,"utf8"));
        if(value&&typeof value==="object"&&!Array.isArray(value)&&Array.isArray(value.files)){
            if(!value.saved_at)value.saved_at=fs.statSync(file).mtime.toISOString();
            return value;
        }
    }catch{}
    return {version:"",entry:"index.html",files:[],saved_at:""};
}

function publicNotification(item){
    return {id:item.id,type:item.type,title:item.title,body:item.body,added_at:item.added_at,read:false,urgency:item.urgency,data:item.data||{}};
}
const server=http.createServer(async(req,res)=>{
    const url=new URL(req.url,"http://localhost");
    let pathname=decodeURIComponent(url.pathname);
    const mount="/apps/native/messages";
    if(pathname===mount)pathname="/";
    else if(pathname.startsWith(mount+"/"))pathname=pathname.slice(mount.length);

    if(req.method==="GET"&&pathname==="/"){
        const page=`<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="theme-color" content="#100b16">
<meta name="description" content="Messages by Lutan Tech. A simple, offline friendly place to manage your SMS conversations and M-PESA messages on Android.">
<title>Messages for Android | Lutan Tech</title>
<style>
:root{color-scheme:dark;--bg:#100b16;--surface:#1b1423;--surface2:#241a2e;--line:#3b2b48;--text:#f7f0fa;--muted:#b7a8c1;--accent:#c44ce0;--accent2:#8e35ad;--green:#8be0b0}
*{box-sizing:border-box}html{scroll-behavior:smooth}body{margin:0;background:radial-gradient(ellipse at 50% -15%,#54235f 0,transparent 48%),var(--bg);color:var(--text);font:16px/1.6 Inter,ui-sans-serif,system-ui,-apple-system,"Segoe UI",sans-serif}a{color:inherit}.wrap{width:min(1080px,calc(100% - 40px));margin:auto}.nav{height:76px;display:flex;align-items:center;justify-content:space-between;border-bottom:1px solid #ffffff12}.brand{display:flex;align-items:center;gap:11px;font-weight:800;letter-spacing:.2px}.mark{width:38px;height:38px;border-radius:12px;background:linear-gradient(145deg,#e05af1,#8234ad);display:grid;place-items:center;font-size:21px;font-weight:900;box-shadow:0 7px 25px #b53bd944}.nav small{color:var(--muted)}.hero{padding:82px 0 70px;display:grid;grid-template-columns:1.2fr .8fr;align-items:center;gap:55px}.eyebrow{display:inline-flex;align-items:center;gap:8px;color:#e4a8f0;background:#c44ce018;border:1px solid #c44ce044;padding:6px 11px;border-radius:30px;font-size:12px;font-weight:800;letter-spacing:1px;text-transform:uppercase}.dot{width:7px;height:7px;border-radius:50%;background:var(--green)}h1{font-size:clamp(42px,6vw,68px);line-height:1.04;letter-spacing:-2.8px;margin:22px 0 18px}h1 span{color:#d66ce9}.lead{max-width:590px;color:var(--muted);font-size:18px;line-height:1.75;margin:0}.actions{display:flex;align-items:center;gap:15px;flex-wrap:wrap;margin-top:30px}.download{display:inline-flex;justify-content:center;align-items:center;gap:10px;padding:14px 21px;border-radius:12px;background:linear-gradient(120deg,#d452e8,#963ab8);text-decoration:none;font-weight:850;box-shadow:0 10px 30px #a83cc544;transition:transform .2s,filter .2s}.download:hover{transform:translateY(-2px);filter:brightness(1.1)}.version{font-size:13px;color:var(--muted)}.device{max-width:310px;width:100%;margin:auto;padding:13px;border-radius:34px;background:linear-gradient(145deg,#55415e,#17111e 35%);border:1px solid #80688b;box-shadow:0 35px 90px #0009;transform:rotate(3deg)}.screen{min-height:390px;border-radius:24px;background:linear-gradient(160deg,#24152d,#120d18);padding:25px 17px;overflow:hidden}.screenbar{display:flex;justify-content:space-between;color:#bda8c9;font-size:11px}.screen h3{font-size:23px;margin:24px 0 4px}.screen p{font-size:11px;color:#a995b5;margin:0 0 20px}.msg{padding:13px;margin:10px 0;border-radius:13px;background:#2c2037;border:1px solid #ffffff0b}.msg b{display:block;font-size:12px}.msg span{display:block;color:#b8a8c1;font-size:10px;margin-top:3px}.msg em{float:right;color:#d783e8;font-size:9px;font-style:normal}.section{padding:68px 0;border-top:1px solid #ffffff12}.section h2{font-size:30px;letter-spacing:-.8px;margin:0 0 10px}.sub{color:var(--muted);margin:0 0 30px;max-width:650px}.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:15px}.feature{padding:22px;border:1px solid var(--line);border-radius:17px;background:linear-gradient(145deg,var(--surface2),var(--surface))}.ico{width:40px;height:40px;border-radius:12px;background:#c44ce01c;color:#e28af0;display:grid;place-items:center;font-size:19px;margin-bottom:15px}.feature h3{font-size:16px;margin:0 0 7px}.feature p{font-size:14px;color:var(--muted);margin:0}.split{display:grid;grid-template-columns:1fr 1fr;gap:45px;align-items:start}.steps{counter-reset:step;display:grid;gap:13px}.step{display:flex;gap:14px;padding:16px;border:1px solid var(--line);border-radius:14px;background:var(--surface)}.step:before{counter-increment:step;content:counter(step);flex:0 0 29px;height:29px;border-radius:9px;display:grid;place-items:center;background:#c44ce022;color:#e69bf0;font-weight:800}.step b{display:block;font-size:14px}.step span{display:block;color:var(--muted);font-size:13px;margin-top:3px}.note{padding:20px;border:1px solid #8d5d9b66;border-radius:15px;background:#4825532b;color:var(--muted);font-size:14px}.note b{color:var(--text)}.faq{display:grid;grid-template-columns:1fr 1fr;gap:14px}.faq article{padding:19px;border-bottom:1px solid var(--line)}.faq h3{font-size:15px;margin:0 0 6px}.faq p{font-size:14px;color:var(--muted);margin:0}.bottom{padding:45px 0 30px;border-top:1px solid #ffffff12;text-align:center}.bottom p{color:var(--muted);font-size:13px;margin:8px 0}.bottom a{color:#dfa0eb;text-decoration:none}.bottom .download{color:white;margin:10px 0 15px}.tiny{font-size:11px!important;color:#8f8099!important}
@media(max-width:760px){.hero{grid-template-columns:1fr;text-align:center;padding:60px 0 55px;gap:45px}.lead{margin:auto}.actions{justify-content:center}.device{max-width:270px}.grid{grid-template-columns:1fr 1fr}.split{grid-template-columns:1fr;gap:25px}.faq{grid-template-columns:1fr}h1{letter-spacing:-1.8px}.section{padding:52px 0}}
@media(max-width:480px){.wrap{width:min(100% - 30px,1080px)}.grid{grid-template-columns:1fr}.nav small{font-size:11px}.hero{padding-top:48px}.screen{min-height:350px}}
</style>
</head>
<body>
<header class="wrap nav"><div class="brand"><div class="mark">M</div><span>Messages</span></div><small>Made by Lutan Tech</small></header>
<main>
<section class="wrap hero">
<div><div class="eyebrow"><i class="dot"></i> Android app · Version 1.0.0</div><h1>Your messages.<br><span>All in one place.</span></h1><p class="lead">A clean way to browse your SMS conversations, keep M-PESA messages together and access your inbox without depending on an internet connection.</p><div class="actions"><a class="download" href="/apps/native/messages/downloads/v1.0.0/messages.apk" download="messages.apk"><span>↓</span> Download for Android</a><span class="version">Version 1.0.0 · APK</span></div></div>
<div class="device" aria-label="Illustrative app preview"><div class="screen"><div class="screenbar"><span>9:41</span><span>● ● ●</span></div><h3>Messages</h3><p>Your conversations</p><div class="msg"><em>SMS</em><b>Safaricom</b><span>Your account message appears here.</span></div><div class="msg"><em>M-PESA</em><b>M-PESA</b><span>Transaction messages, together in one place.</span></div><div class="msg"><em>SMS</em><b>Contacts</b><span>Your conversations, organised for quick access.</span></div><div class="msg"><b>Offline inbox</b><span>Your locally stored messages stay available.</span></div></div></div>
</section>
<section class="section"><div class="wrap"><h2>Made for your everyday inbox</h2><p class="sub">Less digging through messages. More clarity when you need to find something.</p><div class="grid">
<article class="feature"><div class="ico">▤</div><h3>Offline access</h3><p>Browse messages stored on your device without needing an active internet connection.</p></article>
<article class="feature"><div class="ico">◎</div><h3>M-PESA together</h3><p>Keep M-PESA messages organised in one conversation instead of hunting through separate entries.</p></article>
<article class="feature"><div class="ico">⌕</div><h3>Conversation view</h3><p>Open a conversation and load messages in manageable batches.</p></article>
<article class="feature"><div class="ico">♧</div><h3>Contact names</h3><p>Use your contacts to identify people instead of relying on phone numbers alone.</p></article>
<article class="feature"><div class="ico">↗</div><h3>Clickable links</h3><p>Web addresses in messages are recognised so you can open them when needed.</p></article>
<article class="feature"><div class="ico">⇧</div><h3>Import progress</h3><p>Import your existing inbox with visible progress while messages are brought into the app.</p></article>
</div></div></section>
<section class="section"><div class="wrap split"><div><h2>Get started in a minute</h2><p class="sub">Install the app and follow the prompts on your Android device.</p><div class="steps">
<div class="step"><div><b>Download the APK</b><span>Tap the download button on this page.</span></div></div>
<div class="step"><div><b>Open the downloaded file</b><span>Use your browser's download notification or your device's Downloads folder.</span></div></div>
<div class="step"><div><b>Allow installation if prompted</b><span>Android may ask you to allow your browser or file manager to install this app.</span></div></div>
<div class="step"><div><b>Open Messages</b><span>Grant the requested permissions to use the inbox and contact features.</span></div></div>
</div></div><aside><div class="note"><b>About permissions</b><br>The app needs SMS access to read and receive messages and contacts access to show saved contact names. Android controls these permissions and you can review them in your device settings.</div><div class="note" style="margin-top:14px"><b>Works offline</b><br>Your SMS inbox is stored on your device. Internet access is only needed for optional online features such as retrieving app notifications.</div></aside></div></section>
<section class="section"><div class="wrap"><h2>Good to know</h2><p class="sub">A few quick answers before you install.</p><div class="faq">
<article><h3>Does it need internet?</h3><p>No internet connection is needed to browse locally stored SMS messages. Optional online notifications need a connection.</p></article>
<article><h3>Will it delete my normal SMS inbox?</h3><p>The app imports messages for its own display. Keep your original messaging app and backups until you are comfortable with your setup.</p></article>
<article><h3>Why does Android show a security prompt?</h3><p>This APK is downloaded outside the Play Store. Android may ask you to allow installation from the app you used to download it.</p></article>
<article><h3>Who made this app?</h3><p>Messages is developed by Lutan Tech. Visit the website for more about the developer and its work.</p></article>
</div></div></section>
</main>
<footer class="bottom"><div class="wrap"><div class="brand" style="justify-content:center"><div class="mark">M</div><span>Messages</span></div><a class="download" href="/apps/native/messages/downloads/v1.0.0/messages.apk" download="messages.apk">Download Messages v1.0.0</a><p>Developed with care by <a href="https://www.lutan-tech.co.ke">Lutan Tech</a>.</p><p class="tiny">© 2026 Lutan Tech. All rights reserved. Android is a trademark of Google LLC.</p></div></footer>
</body>
</html>`;
        res.writeHead(200,{"Content-Type":"text/html; charset=utf-8","Cache-Control":"no-store","X-Content-Type-Options":"nosniff"});
        return res.end(page);
    }

    if((req.method==="GET"||req.method==="HEAD")&&pathname==="/downloads/v1.0.0/messages.apk"){
        try{
            const stat=fs.statSync(APK_FILE);
            if(!stat.isFile())throw new Error("APK is not a file.");
            res.writeHead(200,{"Content-Type":"application/vnd.android.package-archive","Content-Length":stat.size,"Content-Disposition":'attachment; filename="messages.apk"',"Cache-Control":"public, max-age=3600","X-Content-Type-Options":"nosniff"});
            if(req.method==="HEAD")return res.end();
            const stream=fs.createReadStream(APK_FILE);
            stream.on("error",()=>{if(!res.headersSent)send(res,500,{success:false,error:"Could not read APK."});else res.destroy();});
            return stream.pipe(res);
        }catch(error){
            return send(res,404,{success:false,error:"APK not found. Expected public/downloads/v1.0.0/messages.apk."});
        }
    }

    if((req.method==="GET"||req.method==="HEAD")&&pathname.startsWith("/updates/")){
        const relative=pathname.slice("/updates/".length);
        if(!relative||relative.includes("\\")||relative.split("/").some(part=>!part||part==="."||part===".."))return send(res,400,{success:false,error:"Invalid update path."});
        const updateRoot=path.resolve(__dirname,"public","updates");
        const file=path.resolve(updateRoot,relative);
        if(!file.startsWith(updateRoot+path.sep))return send(res,400,{success:false,error:"Invalid update path."});
        const types={".json":"application/json; charset=utf-8",".html":"text/html; charset=utf-8",".js":"application/javascript; charset=utf-8",".css":"text/css; charset=utf-8",".svg":"image/svg+xml",".png":"image/png",".jpg":"image/jpeg",".jpeg":"image/jpeg",".webp":"image/webp",".woff2":"font/woff2"};
        try{
            const stat=fs.statSync(file);
            if(!stat.isFile())throw new Error("Not a file.");
            const manifest=relative==="manifest.json";
            const immutable=relative.startsWith("versions/");
            res.writeHead(200,{"Content-Type":types[path.extname(file).toLowerCase()]||"application/octet-stream","Content-Length":stat.size,"Cache-Control":manifest?"no-store":immutable?"public, max-age=31536000, immutable":"public, max-age=300","X-Content-Type-Options":"nosniff"});
            if(req.method==="HEAD")return res.end();
            const stream=fs.createReadStream(file);
            stream.on("error",()=>{if(!res.headersSent)send(res,500,{success:false,error:"Could not read update file."});else res.destroy();});
            return stream.pipe(res);
        }catch(error){
            return send(res,404,{success:false,error:"Update file not found."});
        }
    }

    if(req.method==="GET"&&pathname==="/notifications"){
        const notifications=readStore().filter(item=>item.active!==false).sort((a,b)=>Date.parse(b.added_at)-Date.parse(a.added_at)).map(publicNotification);
        return send(res,200,{success:true,version:1,notifications});
    }

    if(pathname==="/admin"||pathname.startsWith("/admin/")){
        if(!authorized(req,res))return;

        if(pathname==="/admin/updates"&&req.method==="GET"){
            res.writeHead(200,{"Content-Type":"text/html; charset=utf-8","Cache-Control":"no-store","X-Content-Type-Options":"nosniff"});
            return res.end(fs.readFileSync(path.join(__dirname,"public","updates.html")));
        }
        if(pathname==="/admin/api/updates"&&req.method==="GET"){
            const manifest=updateManifest();
            return send(res,200,{success:true,manifest});
        }
        if(pathname==="/admin/api/updates"&&req.method==="POST"){
            try{
                const payload=await readUpdateBody(req);
                const version=updateVersion(payload.version);
                const relative=updateRelative(payload.path);
                if(!/^[A-Za-z0-9+/]*={0,2}$/.test(payload.contentBase64||""))throw Object.assign(new Error("Invalid file data."),{status:400});
                const buffer=Buffer.from(payload.contentBase64,"base64");
                if(!buffer.length||buffer.length>20*1024*1024)throw Object.assign(new Error("File must be between 1 byte and 20 MB."),{status:400});
                if(buffer.toString("base64")!==payload.contentBase64)throw Object.assign(new Error("Invalid base64 file data."),{status:400});
                const root=path.resolve(__dirname,"public","updates","versions",version);
                const destination=path.resolve(root,...relative.split("/"));
                if(!destination.startsWith(root+path.sep))throw Object.assign(new Error("Invalid file path."),{status:400});
                fs.mkdirSync(path.dirname(destination),{recursive:true});
                const hash=crypto.createHash("sha256").update(buffer).digest("hex");
                const temp=destination+"."+process.pid+".tmp";
                fs.writeFileSync(temp,buffer,{flag:"w"});
                fs.renameSync(temp,destination);
                const manifest=updateManifest();
                if(manifest.version!==version)manifest.files=[];
                manifest.version=version;
                manifest.saved_at=new Date().toISOString();
                manifest.entry=manifest.entry||"index.html";
                manifest.files=manifest.files.filter(item=>item&&item.path!==relative);
                const existing=manifest.files.findIndex(item=>item&&item.path===relative);
                const record={path:relative,sha256:hash};
                if(existing>=0)manifest.files[existing]=record;else manifest.files.push(record);
                const manifestDir=path.join(__dirname,"public","updates");
                fs.mkdirSync(manifestDir,{recursive:true});
                const manifestFile=path.join(manifestDir,"manifest.json");
                const manifestTemp=manifestFile+"."+process.pid+".tmp";
                fs.writeFileSync(manifestTemp,JSON.stringify(manifest,null,2)+"\n");
                fs.renameSync(manifestTemp,manifestFile);
                return send(res,200,{success:true,version,path:relative,sha256:hash,manifest});
            }catch(error){return send(res,error.status||400,{success:false,error:error.message});}
        }

        if(req.method==="GET"&&pathname==="/admin"){
            res.writeHead(200,{"Content-Type":"text/html; charset=utf-8","Cache-Control":"no-store","X-Content-Type-Options":"nosniff"});
            return res.end(fs.readFileSync(ADMIN_FILE));
        }
        if(pathname==="/admin/api/notifications"&&req.method==="GET")return send(res,200,{success:true,notifications:readStore()});
        if(pathname==="/admin/api/notifications"&&req.method==="POST"){
            try{
                const payload=await readBody(req);
                const incoming=Array.isArray(payload)?payload:Array.isArray(payload.notifications)?payload.notifications:[payload];
                if(!incoming.length)return send(res,400,{success:false,error:"No notifications supplied."});
                const items=readStore();
                const added=incoming.map(item=>normalize(item));
                const ids=new Set(items.map(item=>item.id));
                for(const item of added){if(ids.has(item.id))item.id="NTF-"+crypto.randomUUID();ids.add(item.id);}
                writeStore([...added,...items]);
                return send(res,201,{success:true,added:added.length,notifications:added});
            }catch(error){return send(res,error.status||400,{success:false,error:error.message});}
        }
        const match=pathname.match(/^\/admin\/api\/notifications\/([^/]+)$/);
        if(match){
            const id=match[1],items=readStore(),index=items.findIndex(item=>item.id===id);
            if(index<0)return send(res,404,{success:false,error:"Notification not found."});
            if(req.method==="DELETE"){
                items.splice(index,1);writeStore(items);
                return send(res,200,{success:true});
            }
            if(req.method==="PUT"||req.method==="PATCH"){
                try{
                    const payload=await readBody(req);
                    const next=req.method==="PATCH"?{...items[index],...payload}:payload;
                    items[index]=normalize(next,items[index]);
                    writeStore(items);
                    return send(res,200,{success:true,notification:items[index]});
                }catch(error){return send(res,error.status||400,{success:false,error:error.message});}
            }
        }
        return send(res,404,{success:false,error:"Admin route not found."});
    }

    if(req.method==="GET"&&pathname==="/health")return send(res,200,{success:true});
    send(res,404,{success:false,error:"Not found."});
});
server.listen(PORT,"0.0.0.0",()=>console.log("Notifications API listening on port "+PORT));
