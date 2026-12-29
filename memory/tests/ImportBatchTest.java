package org.localmemory.shell;
import java.io.IOException;
import org.json.*;

// Use only a disposable server with test grants. Never read a production key.
public final class ImportBatchTest implements ImportBatch.Store {
    final String key;
    String journal="{}";
    boolean dropReply;
    int writes;
    ImportBatchTest(String key){this.key=key;}
    public JSONObject load()throws Exception{return new JSONObject(journal);}
    public void save(JSONObject data){journal=data.toString();}
    public JSONObject call(JSONObject args)throws Exception{
        boolean write=!"list".equals(args.getString("operation"));
        if(write)writes++;
        JSONObject r=MemoryStore.local(key,"memory",args);
        if(write&&dropReply){dropReply=false;throw new IOException("lost reply");}
        return r;
    }
    ImportBatch.Plan preview(String text)throws Exception{return ImportBatch.run(this,key,"saved",text,null);}
    void apply(String text)throws Exception{ImportBatch.run(this,key,"saved",text,preview(text));}
    static void check(boolean value,String test){if(!value)throw new AssertionError(test);}
    public static void main(String[] args)throws Exception{
        ImportBatchTest a=new ImportBatchTest("one"),b=new ImportBatchTest("two");
        String first="p1\tЛюблю кофе",next="p1\tЛюблю чай";
        check(a.preview(first).writes.size()==1&&a.writes==0,"preview");
        a.apply(first+"\nTravel");
        check(a.preview(first+"\nTravel").skipped==2,"replay");
        check(b.preview(first).writes.size()==1,"isolated profile");
        b.apply(first);
        ImportBatch.Plan stale=a.preview(next);
        a.apply(next);
        check(a.preview(first).blocked==1&&a.preview(next).skipped==1,"old version");
        try{ImportBatch.run(a,"one","saved",next,stale);throw new AssertionError("stale review");}
        catch(IllegalArgumentException expected){}
        check(a.writes==3&&a.preview("Travel").skipped==1,"no delete by omission");
        try{a.preview("p2\tA\np2\tB");throw new AssertionError("duplicate key");}
        catch(IllegalArgumentException expected){}
        a.dropReply=true;
        try{a.apply("Flight");throw new AssertionError("fault not injected");}
        catch(IOException expected){check("lost reply".equals(expected.getMessage()),"transport");}
        check(a.preview("Flight").skipped==1&&a.writes==4,"ambiguous success");
        for(JSONObject row:rows(a)){
            String text=row.getString("content"),id=row.getString("id");
            if(text.equals("Travel"))a.call(ImportBatch.op("update").put("id",id).put("archived",true));
            if(text.equals("Flight"))a.call(ImportBatch.op("delete").put("id",id));
            if(text.equals("Люблю чай"))a.call(ImportBatch.op("update").put("id",id).put("content","Local edit"));
        }
        check(a.preview("Travel\nFlight\n"+next).blocked==3,"archive, delete, local change");
        check(b.preview(first).skipped==1,"other profile unchanged");
        check(rows(b).length==1,"other profile isolated");
        System.out.println("PASS preview, repeat, offline edit, stale review, old revision, omission, duplicate ID, lost reply, archive, removal, local conflict, isolation");
    }
    static JSONObject[] rows(ImportBatchTest db)throws Exception{
        JSONArray rows=db.call(ImportBatch.op("list").put("include_archived",true)).getJSONArray("memories");
        JSONObject[] result=new JSONObject[rows.length()];
        for(int i=0;i<rows.length();i++)result[i]=rows.getJSONObject(i);
        return result;
    }
}
