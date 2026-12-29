package org.localmemory.shell;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;

/** A client proves folder access with a temporary file. No permanent key crosses this socket. */
final class RefreshReceiver {
    static ServerSocket open() throws IOException {
        ServerSocket server=new ServerSocket();
        try{
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),17302),3);
            return server;
        }catch(IOException e){server.close();throw e;}
    }

    static void run(ServerSocket server,Predicate<String> accept){
        while(!server.isClosed()){
            try(Socket client=server.accept()){
                client.setSoTimeout(2000);
                InputStream in=new BufferedInputStream(client.getInputStream());
                StringBuilder header=new StringBuilder();
                while(header.length()<4096){
                    int c=in.read();
                    if(c<0)break;
                    header.append((char)c);
                    int n=header.length();
                    if(c=='\n' && n>=4 && header.substring(n-4).equals("\r\n\r\n"))break;
                }
                String line=header.toString().split("\r\n",2)[0];
                boolean ok=header.toString().endsWith("\r\n\r\n") &&
                    line.matches("POST /refresh/[a-f0-9]{32} HTTP/1\\.[01]") &&
                    accept.test(line.substring("POST /refresh/".length(), "POST /refresh/".length()+32));
                String msg=ok?"index requested":"request rejected";
                client.getOutputStream().write(("HTTP/1.1 "+(ok?"202 Accepted":"403 Forbidden")+
                    "\r\nConnection: close\r\nContent-Length: "+msg.length()+"\r\n\r\n"+msg).getBytes(StandardCharsets.US_ASCII));
            }catch(IOException ignored){ /* Disconnected or closing. */ }
        }
    }
}
