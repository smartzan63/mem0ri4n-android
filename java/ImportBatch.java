package org.localmemory.shell;

import org.json.*;
import java.util.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.io.IOException;

/** One personal account per local import scope. Only the owner UI can submit a batch. */
final class ImportBatch {
    interface Store {
        JSONObject call(JSONObject args) throws Exception;
        JSONObject load() throws Exception;
        void save(JSONObject state) throws Exception;
    }
    static String hash(String value)throws Exception{
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder out=new StringBuilder();
        for(byte b:digest)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    static final class Plan {
        final StringBuilder review=new StringBuilder();
        final List<JSONObject> writes=new ArrayList<>();
        int skipped,blocked;
        String display(){
            return writes.size()+(writes.size()==1?" change · ":" changes · ")+skipped+" unchanged · "+blocked+" held\n"+review;
        }
    }
    static JSONObject op(String name)throws Exception{return new JSONObject().put("operation",name);}
    static synchronized Plan run(Store db,String account,String source,String text,Plan approved)throws Exception{
        if(!account.matches("[a-z0-9-]{1,32}")||!source.matches("[a-z0-9-]{1,32}")
                ||text.trim().isEmpty()||text.length()>32000)throw new IllegalArgumentException("Use a source label of 1 to 32 lowercase letters, digits or hyphens. Enter up to 32,000 characters.");
        String owner=hash(account.trim());
        JSONObject state=db.load();
        if(state.has("owner")&&!owner.equals(state.getString("owner")))
            throw new IllegalArgumentException("Different personal profile. Nothing imported.");
        state.put("owner",owner);
        Map<String,JSONObject> byKey=new HashMap<>();
        Set<String> seen=new HashSet<>(),contents=new HashSet<>();
        for(int offset=0;;){
            JSONArray page=db.call(op("list").put("limit",40).put("offset",offset).put("include_archived",true)).getJSONArray("memories");
            for(int i=0;i<page.length();i++){
                JSONObject m=page.getJSONObject(i),meta=m.getJSONObject("metadata");
                if(!("import-"+account).equals(m.getString("scope"))||!owner.equals(meta.optString("profile")))
                    throw new IllegalArgumentException("Unrecognised scope or profile. Nothing imported.");
                String key=meta.getString("source_key");
                if(byKey.put(key,m)!=null)throw new IOException("Ambiguous memory");
                contents.add(hash(m.getString("content")));
            }
            if(page.length()==0)break;
            offset+=page.length();
            if(offset>10000)throw new IOException("Scope too large");
        }
        Plan plan=new Plan();
        for(String line:text.split("\\r?\\n")){
            if(line.trim().isEmpty())continue;
            String[] fields=line.split("\\t",2);
            String content=fields[fields.length-1].trim();
            if(content.isEmpty()||content.length()>5000||fields[0].trim().isEmpty()||seen.size()>=50)
                throw new IllegalArgumentException("Use up to 50 entries of 1 to 5,000 characters.");
            String digest=hash(content);
            String key=hash(owner+"/"+source+"/"+(fields.length==2?"id/"+fields[0]:"text/"+digest));
            if(!seen.add(key))throw new IllegalArgumentException("Repeated entry in this batch. Keep one copy.");
            JSONObject m=byKey.get(key);
            JSONObject previous=state.optJSONObject(key);
            boolean edit=m!=null;
            int rev=1;
            String reason=null;
            if(edit){
                JSONObject meta=m.getJSONObject("metadata");
                String old=hash(m.getString("content"));
                rev=meta.getInt("revision")+1;
                if(m.getBoolean("archived"))reason="Archived";
                else if(!old.equals(meta.optString("digest"))||previous==null||
                        !old.equals(previous.optString("digest"))||
                        !m.getString("id").equals(previous.optString("id",m.getString("id"))))
                    reason="Local change or incomplete history";
                else if(old.equals(digest)){plan.skipped++;continue;}
                else if(previous.has(digest))reason="Older revision";
            }else if(previous!=null)reason="Removed or unconfirmed write";
            if(reason==null&&!contents.add(digest))reason="Same text in another entry";
            if(reason!=null){
                plan.blocked++;
                plan.review.append("\nHeld · ").append(reason).append("\n").append(content).append("\n");
                continue;
            }
            JSONObject meta=new JSONObject().put("origin","personal-import").put("profile",owner)
                .put("source",source).put("source_key",key).put("digest",digest)
                .put("revision",rev).put("trust","reference only");
            JSONObject write=op(edit?"update":"create").put("content",content)
                .put("metadata",meta).put("category","insights")
                .put("tags",new JSONArray().put("personal-import").put(source));
            if(edit){
                write.put("id",m.getString("id"));
                plan.review.append("\nReplace\n").append(m.getString("content")).append("\nWith\n");
            }else plan.review.append("\nAdd\n");
            plan.review.append(content).append("\n");
            plan.writes.add(write);
        }
        if(approved==null)return plan;
        if(!approved.display().equals(plan.display())||!approved.writes.toString().equals(plan.writes.toString()))
            throw new IllegalArgumentException("Memory changed. Review again.");
        for(JSONObject w:plan.writes){
            JSONObject meta=w.getJSONObject("metadata");
            String key=meta.getString("source_key"),digest=meta.getString("digest");
            JSONObject history=state.optJSONObject(key);
            if(history==null)history=new JSONObject();
            history.put("digest",digest).put(digest,true);
            state.put(key,history);
            db.save(state); // A lost reply must never cause a second create.
            JSONObject reply=db.call(w);
            if(!("import-"+account).equals(reply.getString("scope"))||!w.getString("content").equals(reply.getString("content"))
                    ||!key.equals(reply.getJSONObject("metadata").getString("source_key"))
                    ||(w.has("id")&&!w.getString("id").equals(reply.getString("id"))))throw new IOException("Unexpected write result");
            history.put("id",reply.getString("id"));
            db.save(state);
            if(reply.optJSONArray("superseded")!=null&&reply.getJSONArray("superseded").length()>0)
                throw new IllegalArgumentException("Similar imported memory archived. Review the remaining entries again.");
        }
        return plan;
    }
}
