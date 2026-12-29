package org.localmemory.shell;

import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.net.*;
import java.io.*;

/** Single local MCP call. Never repeat a write on an ambiguous response. */
final class MemoryStore {
    static JSONObject local(String key,String name,JSONObject args)throws Exception{
        JSONObject request=new JSONObject().put("jsonrpc","2.0").put("id",1).put("method","tools/call")
            .put("params",new JSONObject().put("name",name).put("arguments",args));
        byte[] bytes=request.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn=(HttpURLConnection)new URL("http://127.0.0.1:17301/mcp").openConnection(Proxy.NO_PROXY);
        conn.setConnectTimeout(1200);conn.setReadTimeout(18000);
        conn.setInstanceFollowRedirects(false);conn.setUseCaches(false);
        conn.setDoOutput(true);conn.setFixedLengthStreamingMode(bytes.length);
        conn.setRequestProperty("content-type","application/json");
        conn.setRequestProperty("x-api-key",key);
        try{
            try(OutputStream out=conn.getOutputStream()){out.write(bytes);}
            if(conn.getResponseCode()!=200)throw new IOException("MCP refused");
            StringBuilder sb=new StringBuilder();
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(conn.getInputStream(),StandardCharsets.UTF_8))){
                for(String s;(s=reader.readLine())!=null;){
                    if(sb.length()+s.length()>1000000)throw new IOException("Large response");
                    sb.append(s);
                }
            }
            JSONObject response=new JSONObject(sb.toString()).getJSONObject("result");
            if(response.optBoolean("isError"))throw new IOException("MCP operation failed");
            return new JSONObject(response.getJSONArray("content").getJSONObject(0).getString("text"));
        }finally{conn.disconnect();}
    }
}
