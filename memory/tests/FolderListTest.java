package org.localmemory.shell;

import java.io.IOException;
import java.util.*;
import org.localmemory.shell.FolderList.Folder;

/** Run with memory/tests/folder_list.py. */
public final class FolderListTest {
    static void check(boolean value,String test){if(!value)throw new AssertionError(test);}
    static void fails(java.util.concurrent.Callable<?> work,String test)throws Exception{
        try{work.call();}catch(IOException expected){return;}
        throw new AssertionError(test);
    }
    public static void main(String[] args)throws Exception{
        // The preferences of a 0.9.0 installation.
        Map<String,Object> old=new HashMap<>();
        old.put("tree","content://x/tree/journal");old.put("auto",true);
        old.put("tree_red","content://x/tree/red");old.put("tree_red_replace","token");
        old.put("appearance",2);
        FolderList list=FolderList.migrate("journal,red,blue,agent;wiki,red-docs,blue;Journal,Red Docs,Blue",old);
        check(list.scopes().equals("journal,red,blue,agent")&&list.repos().equals("wiki,red-docs,blue"),"same IDs");
        check(list.readers().equals("la,la,la"),"both clients read");
        Folder home=list.folders.get(0),red=list.find("red"),blue=list.find("blue");
        check(home.auto&&home.tree.endsWith("journal")&&home.replace==null,"primary");
        check(!red.auto&&red.tree.endsWith("red")&&red.replace.equals("token")&&red.name.equals("Red Docs"),"second");
        check(blue.tree==null&&!blue.auto,"not selected");
        check(FolderList.parse(list.toString()).toString().equals(list.toString()),"round trip");
        for(String bad:new String[]{"","a;b;c","a,b;a,b;A,B","a,health-probe,b;a,c;A,C","a,import-x,b;a,c;A,C","a,a;a;A"})
            fails(()->FolderList.migrate(bad,old),"mapping "+bad);
        for(String bad:new String[]{"","{}","{\"version\":2}",list.toString().replace("\"red\"","\"journal\""),
                list.toString().replace("\"red\"","\"import-x\""),list.toString().replace("\"red\"","\"agent\"")})
            fails(()->FolderList.parse(bad),"list "+bad);

        // IDs from names.
        for(String[] pair:new String[][]{{"My Notes!","my-notes"},{"Red","red-2"},{"red docs","red-docs-2"},{"agent","agent-2"},
                {"2026","folder-2026"},{"Import X","folder-import-x"},{"Health probe","folder-health-probe"},{"???","folder"},
                {"a b","a-b"},{"x".repeat(200),"x".repeat(40)}})
            check(list.freeId(pair[0]).equals(pair[1]),pair[0]+" gave "+list.freeId(pair[0]));

        // Up to 16 folders, each with its own switches.
        FolderList many=FolderList.migrate("notes,agent;notes;Notes",new HashMap<>());
        for(int i=1;i<16;i++){
            String id=many.freeId("Same name");
            Folder f=new Folder(id,id,"Same name");
            f.local=i%2==0;f.assistant=i%3==0;
            many.folders.add(f);
        }
        many.check();
        check(many.folders.size()==16&&many.readers().startsWith("la,-,l,a,l,-,la"),many.readers());
        many.folders.add(new Folder("extra","extra","Extra"));
        fails(many::check,"17 folders");
        many.folders.remove(16);
        many.folders.get(0).local=false;
        fails(many::check,"primary without the local client");

        // A backup never carries links, and a restore keeps those of this device.
        check(!list.portable().contains("content://")&&!list.portable().contains("token"),"portable");
        red.assistant=false;
        Folder green=new Folder("green","gone","Green");
        green.tree="content://green";
        list.folders.add(green);
        list.folders.add(new Folder("unused","unused","Not selected"));
        list.removed.put("gone","token");
        FolderList backup=FolderList.parse("{\"version\":1,\"assistant\":\"agent\",\"folders\":["
            +"{\"scope\":\"journal\",\"repo\":\"wiki\",\"name\":\"Old name\",\"local\":true,\"assistant\":true},"
            +"{\"scope\":\"red\",\"repo\":\"red-docs\",\"name\":\"Red\",\"local\":true,\"assistant\":true},"
            +"{\"scope\":\"gone\",\"repo\":\"gone\",\"name\":\"Gone\",\"local\":false,\"assistant\":true}]}");
        FolderList next=list.restore(backup);
        check(next.scopes().equals("journal,red,gone,green,agent"),next.scopes());
        check(next.readers().equals("la,l,a,la")&&next.removals().isEmpty(),"switches");
        check(next.repos().equals("wiki,red-docs,gone,gone-2")&&next.find("green").tree!=null,next.repos());
        check(next.find("red").tree.endsWith("red")&&next.find("gone").tree==null&&next.folders.get(0).name.equals("Journal"),"links");
        fails(()->FolderList.migrate("agent,other;x;X",Collections.singletonMap("tree","content://x")).restore(backup),"assistant is a folder here");
        check(FolderList.migrate("notes,assistant;gone;Notes",new HashMap<>()).restore(backup).scopes().equals("journal,red,gone,agent"),"new installation");
        System.out.println("PASS migration, IDs, limits, switches, restore");
    }
}
