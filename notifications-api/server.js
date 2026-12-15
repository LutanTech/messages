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
const MAX_BODY=1024*1024;
const DEBUG_FILE=path.join(__dirname,"debug.txt");
function debug(event,details={}){
    const line=JSON.stringify({time:new Date().toISOString(),pid:process.pid,event,...details})+"\n";
    try{fs.appendFileSync(DEBUG_FILE,line,{encoding:"utf8"});}catch(error){console.error("DEBUG FILE WRITE FAILED:",error.message);}
}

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
function publicNotification(item){
    return {id:item.id,type:item.type,title:item.title,body:item.body,added_at:item.added_at,read:false,urgency:item.urgency,data:item.data||{}};
}
const server=http.createServer(async(req,res)=>{
    const started=Date.now();
    const url=new URL(req.url,"http://localhost");
    let pathname=decodeURIComponent(url.pathname);
    const mount="/apps/native/messages";
    if(pathname===mount)pathname="/";
    else if(pathname.startsWith(mount+"/"))pathname=pathname.slice(mount.length);

    debug("request",{method:req.method,url:req.url,original_path:url.pathname,normalized_path:pathname,host:req.headers.host||"",forwarded_host:req.headers["x-forwarded-host"]||"",forwarded_uri:req.headers["x-original-uri"]||req.headers["x-forwarded-uri"]||"",forwarded_prefix:req.headers["x-forwarded-prefix"]||"",user_agent:req.headers["user-agent"]||""});
    res.on("finish",()=>debug("response",{method:req.method,url:req.url,status:res.statusCode,duration_ms:Date.now()-started}));

    if(req.method==="GET"&&pathname==="/notifications"){
        const notifications=readStore().filter(item=>item.active!==false).sort((a,b)=>Date.parse(b.added_at)-Date.parse(a.added_at)).map(publicNotification);
        return send(res,200,{success:true,version:1,notifications});
    }

    if(pathname==="/admin"||pathname.startsWith("/admin/")){
        if(!authorized(req,res))return;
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
    send(res,404,{success:false,error:"No route matched this request.",diagnostic:{method:req.method,requested_path:url.pathname,normalized_path:pathname,application_mount:mount,known_routes:["GET /notifications","GET /health","GET /admin","GET /admin/api/notifications","POST /admin/api/notifications","PUT|PATCH|DELETE /admin/api/notifications/:id"],hint:pathname==="/admin"?"The request reached this Node.js server, but the admin route was not matched. Check the deployed server.js and Passenger application mapping.": "Check the requested path and the Passenger application URL mapping."}});
});
server.on("clientError",error=>debug("client_error",{message:error.message,code:error.code||""}));
process.on("uncaughtException",error=>{debug("uncaught_exception",{message:error.message,stack:error.stack||""});console.error(error);});
process.on("unhandledRejection",error=>debug("unhandled_rejection",{message:error?.message||String(error),stack:error?.stack||""}));
server.listen(PORT,"0.0.0.0",()=>{debug("startup",{port:PORT,node:process.version,app_directory:__dirname,admin_file_exists:fs.existsSync(ADMIN_FILE),data_file:DATA_FILE,admin_password_configured:!!ADMIN_PASSWORD});console.log("Notifications API listening on port "+PORT);});
