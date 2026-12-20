// Local-only verification fixture. The TLS key stays in this process in memory.
// Only the public key is passed to tls.py to issue a disposable test certificate.
import {generateKeyPairSync} from "node:crypto";
import {createInterface} from "node:readline";
import {createServer} from "node:https";
import {request} from "node:http";
import {connect} from "node:net";
import {once} from "node:events";

const [port,http,ws] = process.argv.slice(2).map(Number);
if (![port,http,ws].every(n=>Number.isInteger(n) && n >=1024 && n<65536 && n!==3306)) throw Error("unexpected lab ports");
const {privateKey,publicKey} = generateKeyPairSync("rsa",{modulusLength:2048});
const lines = createInterface({input:process.stdin});
console.log("PUBLIC",publicKey.export({type:"spki",format:"der"}).toString("base64"));
const [input]=await once(lines,"line");
const {response,proof}=JSON.parse(input);
if (!/^[a-zA-Z0-9_-]{43,128}$/.test(proof)) throw Error("missing proxy credential");
const cert=Buffer.from(response,"base64").toString("ascii");
const loopback="127.0.0.1";
const allowedHost=loopback+":"+port;
let pages=0,upgrades=0,tls12=0,tls13=0;
const temporary=privateKey.export({type:"pkcs8",format:"pem"});
const server=createServer({key:temporary,cert,minVersion:"TLSv1.2"},(req,res)=>{
  if(req.headers.host!==allowedHost || req.method!=="GET" || !req.url.startsWith("/")) {
    res.writeHead(400); res.end(); return;
  }
  pages++;
  const incoming=request({host:loopback,port:http,path:req.url,headers:{host:allowedHost}},reply=>{
    res.writeHead(reply.statusCode,reply.headers); reply.pipe(res);
  });
  incoming.on("error",()=>res.destroy());
  incoming.end();
});
server.on("secureConnection",sock=>{
  if(sock.getProtocol()==="TLSv1.3") tls13++;
  else if(sock.getProtocol()==="TLSv1.2") tls12++;
});
server.on("upgrade",(req,front,head)=>{
  if(req.headers.host!==allowedHost || req.method!=="GET" || req.url!=="/ws" || req.headers.origin!=="https://"+allowedHost){
    front.destroy(); return;
  }
  const backend=connect(ws,loopback);
  backend.on("error",()=>front.destroy());
  front.on("error",()=>backend.destroy());
  backend.on("close",()=>front.destroy());
  front.on("close",()=>backend.destroy());
  backend.on("connect",()=>{
    upgrades++;
    let frame="GET /ws HTTP/1.1\r\n";
    // Rebuild the handshake. Never forward identity fields supplied by the browser.
    for (const name of ["host","origin","connection","upgrade","sec-websocket-key","sec-websocket-version"]) {
      if (!req.headers[name]) { backend.destroy(); return; }
      frame += name+": "+req.headers[name]+"\r\n";
    }
    frame += "X-Chat-Proxy: "+proof+"\r\nX-Chat-Client: "+front.remoteAddress+"\r\n";
    backend.write(frame+"\r\n");
    if(head.length)backend.write(head);
    front.pipe(backend).pipe(front);
  });
});
server.listen(port,loopback);
await once(server,"listening");
console.log("LAB READY");
const done = () => {
  server.close();
  console.log("COUNTS",pages,upgrades,tls12,tls13);
  process.exit(0);
};
lines.once("line",done);
lines.once("close",done);
setTimeout(done,120000).unref();
