package org.localmemory.shell;

import java.io.IOException;
import java.util.*;
import org.json.*;

/** The folders of this installation, as saved in the app. No Android calls, so a JVM test can run it. */
final class FolderList {
    static final int LIMIT=16;

    static final class Folder {
        // Clients and stored rows use both IDs, so they never change.
        final String scope, repo;
        String name, tree, replace;
        boolean auto, local=true, assistant=true;
        Folder(String scope,String repo,String name){this.scope=scope;this.repo=repo;this.name=name;}
    }

    // The first folder is the primary one.
    final List<Folder> folders=new ArrayList<>();
    final String assistant;
    /** Scope and token of each removed folder whose index the next start deletes. */
    final Map<String,String> removed=new LinkedHashMap<>();

    FolderList(String assistant){this.assistant=assistant;}

    Folder find(String scope){
        for(Folder f:folders)if(f.scope.equals(scope))return f;
        return null;
    }

    private static boolean validId(String id){
        return id.matches("[a-z][a-z0-9-]{0,63}")&&!id.startsWith("import-")&&!id.equals("health-probe");
    }
    static boolean validName(String name){
        return name.equals(name.trim())&&!name.isEmpty()&&name.length()<=120&&name.codePoints().noneMatch(Character::isISOControl);
    }

    FolderList check()throws IOException{
        Set<String> scopes=new HashSet<>(),repos=new HashSet<>();
        boolean ok=!folders.isEmpty()&&folders.size()<=LIMIT&&validId(assistant)&&scopes.add(assistant)&&folders.get(0).local;
        for(Folder f:folders)ok&=validId(f.scope)&&scopes.add(f.scope)&&f.repo.matches("[a-z][a-z0-9-]{0,63}")
            &&repos.add(f.repo)&&validName(f.name);
        if(!ok)throw new IOException("Invalid folder list");
        return this;
    }

    static FolderList parse(String text)throws IOException{
        try{
            JSONObject data=new JSONObject(text);
            if(data.getInt("version")!=1)throw new IOException("This folder list needs another app version");
            FolderList list=new FolderList(data.getString("assistant"));
            JSONArray rows=data.getJSONArray("folders");
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                Folder f=new Folder(row.getString("scope"),row.getString("repo"),row.getString("name"));
                f.tree=row.has("tree")?row.getString("tree"):null;
                f.replace=row.has("replace")?row.getString("replace"):null;
                f.auto=row.optBoolean("auto");
                f.local=row.getBoolean("local");
                f.assistant=row.getBoolean("assistant");
                list.folders.add(f);
            }
            JSONObject gone=data.optJSONObject("removed");
            if(gone!=null)for(Iterator<String> keys=gone.keys();keys.hasNext();){
                String scope=keys.next();
                list.removed.put(scope,gone.getString(scope));
            }
            return list.check();
        }catch(JSONException e){throw new IOException("Damaged folder list");}
    }

    private JSONObject json(boolean device){
        try{
            JSONArray rows=new JSONArray();
            for(Folder f:folders){
                JSONObject row=new JSONObject().put("scope",f.scope).put("repo",f.repo).put("name",f.name)
                    .put("local",f.local).put("assistant",f.assistant);
                // Null removes the key.
                if(device)row.put("tree",f.tree).put("replace",f.replace).put("auto",f.auto);
                rows.put(row);
            }
            JSONObject data=new JSONObject().put("version",1).put("assistant",assistant).put("folders",rows);
            if(device)data.put("removed",new JSONObject(removed));
            return data;
        }catch(JSONException impossible){throw new AssertionError(impossible);}
    }
    @Override public String toString(){return json(true).toString();}
    /** The part that is still true on another device: no folder links, no pending work. */
    String portable(){return json(false).toString();}

    /** "scopes;repos;names" as saved by 0.8.5 to 0.9.0, or the same from the build profile. */
    static FolderList migrate(String mapping,Map<String,?> old)throws IOException{
        String[] parts=mapping.split(";",-1);
        if(parts.length!=3)throw new IOException("Damaged folder list");
        String[] scopes=parts[0].split(",",-1),repos=parts[1].split(",",-1),names=parts[2].split(",",-1);
        int n=repos.length;
        if(scopes.length!=n+1||names.length!=n)throw new IOException("Damaged folder list");
        FolderList list=new FolderList(scopes[n]);
        for(int i=0;i<n;i++){
            Folder f=new Folder(scopes[i],repos[i],names[i]);
            String suffix=i==0?"":"_"+scopes[i];
            f.tree=(String)old.get("tree"+suffix);
            f.replace=(String)old.get("tree"+suffix+"_replace");
            f.auto=Boolean.TRUE.equals(old.get("auto"+suffix));
            list.folders.add(f);
        }
        return list.check();
    }

    /** A free scope ID from a name already written in Latin letters. */
    String freeId(String latin){
        String id=latin.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("^-+|-+$","");
        if(id.length()>40)id=id.substring(0,40).replaceAll("-+$","");
        if(id.isEmpty())id="folder";
        if(!validId(id))id="folder-"+id;
        Set<String> used=new HashSet<>(Collections.singleton(assistant));
        for(Folder f:folders){used.add(f.scope);used.add(f.repo);}
        String base=id;
        for(int i=2;used.contains(id);i++)id=base+"-"+i;
        return id;
    }

    /** The list after a restore. Folder links and switches of this device win. */
    FolderList restore(FolderList backup)throws IOException{
        FolderList list=new FolderList(backup.assistant);
        for(Folder b:backup.folders){
            Folder mine=find(b.scope),f=new Folder(b.scope,b.repo,mine==null?b.name:mine.name);
            Folder from=mine==null?b:mine;
            f.tree=from.tree;f.replace=from.replace;f.auto=from.auto;f.local=from.local;f.assistant=from.assistant;
            if(list.folders.isEmpty())f.local=true;
            list.folders.add(f);
        }
        // The restored database has no rows of these folders. Keep the linked ones, with a free index ID.
        for(Folder f:folders)if(list.find(f.scope)==null&&f.tree!=null){
            Folder kept=f;
            if(list.folders.stream().anyMatch(x->x.repo.equals(f.repo))){
                kept=new Folder(f.scope,list.freeId(f.repo),f.name);
                kept.tree=f.tree;kept.replace=f.replace;kept.auto=f.auto;kept.local=f.local;kept.assistant=f.assistant;
            }
            list.folders.add(kept);
        }
        try{return list.check();}
        catch(IOException e){throw new IOException("The folders of this backup do not fit the folders in the app");}
    }

    String scopes(){return join(f->f.scope)+","+assistant;}
    String repos(){return join(f->f.repo);}
    String readers(){return join(f->f.local?f.assistant?"la":"l":f.assistant?"a":"-");}
    String join(java.util.function.Function<Folder,String> field){
        StringJoiner out=new StringJoiner(",");
        for(Folder f:folders)out.add(field.apply(f));
        return out.toString();
    }
    String removals(){
        StringJoiner out=new StringJoiner(",");
        for(Map.Entry<String,String> r:removed.entrySet())out.add(r.getKey()+":"+r.getValue());
        return out.toString();
    }
    /** What the server reads only at its start. */
    String access(){return scopes()+";"+repos()+";"+readers();}
}
