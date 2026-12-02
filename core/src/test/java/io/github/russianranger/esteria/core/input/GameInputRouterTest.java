package io.github.russianranger.esteria.core.input;
import io.github.russianranger.esteria.core.presentation.InputSink;
import java.io.IOException;
import java.util.*;

public final class GameInputRouterTest {
    static final class Sink implements InputSink {
        final Set<Integer> keys = new HashSet<>(); final List<String> events = new ArrayList<>();
        int mask, dx, dy, x, y, releases;
        int acceptedSequences,lastSequenceLength;boolean rejectSequence;
        public void key(int key,boolean down){if(down)keys.add(key);else keys.remove(key);events.add(key+":"+down);}
        public void keySequence(int[] codes,boolean[] states)throws IOException{
            if(rejectSequence)throw new InputSink.BatchRejected("TEST_ONLY_QUEUE_REFUSAL");
            check(codes.length<=256,"Keyboard exceeded real transport batch limit");
            acceptedSequences++;lastSequenceLength=codes.length;
            for(int i=0;i<codes.length;i++)key(codes[i],states[i]);
        }
        public void pointer(int x,int y,int mask){this.x=x;this.y=y;this.mask=mask;}
        public void relativeMotion(int dx,int dy){this.dx+=dx;this.dy+=dy;}
        final List<Integer> buttonEvents=new ArrayList<>();
        public void buttons(int mask){this.mask=mask;buttonEvents.add(mask);}
        public void releaseAll(){keys.clear();mask=0;releases++;}
    }
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    public static void main(String[] args)throws Exception {
        Sink sink=new Sink();GameInputRouter router=new GameInputRouter(sink);
        router.sticks(.3f,-.7f,0,0,0,0);check(sink.keys.containsAll(Arrays.asList((int)'w',(int)'e')),"forward and strafe");
        check(!router.hasStickMotion(),"held movement uses its key edge without camera ticks");
        router.sticks(.2f,0,0,0,0,0);check(sink.keys.equals(Collections.singleton((int)'e')),"deadzone hysteresis");
        router.sticks(.1f,0,1,0,0,0);check(sink.keys.isEmpty()&&sink.mask==4,"camera holds right mouse");
        check(router.hasStickMotion(),"deflected camera starts integration");
        router.step(.02);check(sink.dx==20,"frame integrated camera motion");
        int original=sink.dx;
        router.setLookPercent(75);router.step(.02);check(sink.dx-original==15,"precise stick sensitivity");
        original=sink.dx;
        router.setLookPercent(150);router.step(.02);check(sink.dx-original==30,"fast stick sensitivity");
        router.setLookPercent(100);
        router.sticks(0,0,0,0,0,0);check(sink.mask==0,"neutral camera releases mouse");
        check(!router.hasStickMotion(),"centering the right stick stops integration");
        router.button(GameInputRouter.Button.Y,true);router.button(GameInputRouter.Button.Y,true);router.button(GameInputRouter.Button.Y,false);
        check(router.cursorMode(),"cursor toggle");router.button(GameInputRouter.Button.A,true);check(sink.mask==1,"cursor A clicks");
        router.touch(500,-5,400,200,800,400,true);check(sink.x==799&&sink.y==0,"touch coordinates clamp");
        router.button(GameInputRouter.Button.A,false);check(sink.mask==1,"touch retains its click source");
        router.touch(0,0,400,200,800,400,false);check(sink.mask==0,"all click sources release");
        for(int[] view:new int[][]{{800,450},{1280,720},{1920,1080}}) {
            for(int x:new int[]{0,1})for(int y:new int[]{0,1}) {
                router.touch(x*(view[0]-1),y*(view[1]-1),view[0],view[1],1280,720,false);
                check(sink.x==x*1279 && sink.y==y*719,"every viewport corner reaches the guest edge");
            }
        }
        router.sticks(0,0,1,0,0,0);
        router.setLookPercent(75);original=sink.dx;router.step(.04);
        check(sink.dx-original==21 && sink.mask==0,"precise pointer sensitivity on the next tick");
        router.setLookPercent(150);original=sink.dx;router.step(.04);
        check(sink.dx-original==42 && sink.mask==0,"fast pointer sensitivity on the next tick");
        router.sticks(0,-1,0,0,0,0);check(sink.keys.contains(0xff52),"cursor movement navigates menus");
        router.release();check(sink.keys.isEmpty()&&sink.mask==0,"focus loss neutralizes");
        router.sticks(0,0,0,1,0,0);
        check(router.hasStickMotion(),"deflected pointer starts integration after re-entry");
        router.release();
        check(!router.hasStickMotion(),"pause or focus loss ends the pointer clock");
        sink.events.clear();KeyboardText.commit(sink,"Az!\n");
        check(sink.events.equals(Arrays.asList("65505:true","97:true","97:false","65505:false","122:true","122:false","65505:true","49:true","49:false","65505:false","65293:true","65293:false")),"shift and base-key text");
        int before=sink.events.size();try{KeyboardText.commit(sink,"valid☃");throw new AssertionError("Unicode silently accepted");}catch(IOException expected){}
        check(sink.events.size()==before,"unsupported commit sends no partial text");
        KeyboardText.Composition composition=new KeyboardText.Composition();
        sink.events.clear();check(composition.stage("ab"),"composition stages");composition.delete(sink,1);
        check(sink.events.isEmpty(),"composition backspace does not delete existing game text");
        composition.finish(sink);check(sink.events.equals(Arrays.asList("97:true","97:false")),"remaining draft commits");
        composition.finish(sink);check(sink.events.size()==2,"finish does not duplicate committed draft");
        sink.events.clear();composition.stage("go");composition.enter(sink);
        check(sink.events.equals(Arrays.asList("103:true","103:false","111:true","111:false","65293:true","65293:false")),"Enter preserves pending composition");
        sink.events.clear();composition.stage("ab");composition.delete(sink,3);composition.finish(sink);
        check(sink.events.equals(Arrays.asList("65288:true","65288:false")),"only deletion beyond staged draft reaches game");
        sink.events.clear();composition.stage("cancelled");composition.clear();composition.finish(sink);
        check(sink.events.isEmpty(),"discarded stale draft never commits");
        composition.stage("a".repeat(64));int batches=sink.acceptedSequences;composition.enter(sink);
        check(sink.events.size()==130&&sink.lastSequenceLength==130&&sink.acceptedSequences==batches+1,
                "64-character draft and Enter share one accepted atomic sequence");
        check(sink.events.subList(128,130).equals(Arrays.asList("65293:true","65293:false")),"Enter follows the complete draft");
        sink.events.clear();composition.stage("A".repeat(64));
        try{composition.enter(sink);throw new AssertionError("over-limit input event batch accepted");}catch(KeyboardText.RejectedText expected){}
        check(sink.events.isEmpty(),"rejected shifted draft and Enter send no partial text");composition.finish(sink);
        check(sink.events.size()==256,"event-cap refusal preserves editable draft without changing64textlimit");
        sink.events.clear();KeyboardText.Composition editor=new KeyboardText.Composition();editor.stage("go");editor.submit(sink);
        check(sink.events.equals(Arrays.asList("103:true","103:false","111:true","111:false","65293:true","65293:false"))&&!editor.isOpen(),
                "editor Done submits pending text then Enter and closes its connection");
        before=sink.events.size();
        try{editor.submit(sink);throw new AssertionError("late action/key event submitted twice");}catch(KeyboardText.RejectedText expected){}
        check(sink.events.size()==before&&!editor.stage("late"),"closed connection cannot repeat an editor submission");
        sink.events.clear();editor=new KeyboardText.Composition();editor.commit(sink,"ok");sink.events.clear();editor.submit(sink);
        check(sink.events.equals(Arrays.asList("65293:true","65293:false")),"editor Done sends Enter for already committed IME text without duplicating it");
        sink.events.clear();editor=new KeyboardText.Composition();editor.stage("retry");sink.rejectSequence=true;
        try{editor.submit(sink);throw new AssertionError("queue refusal was hidden");}catch(IOException expected){}
        check(editor.isOpen()&&sink.events.isEmpty(),"queue refusal preserves the editable draft and sends no events");sink.rejectSequence=false;
        editor.submit(sink);check(sink.events.size()==12&&sink.events.get(10).equals("65293:true"),"retry sends the complete retained draft and one Enter");
        sink.events.clear();editor=new KeyboardText.Composition();editor.stage("cancelled on Back or pause");editor.invalidate();
        try{editor.submit(sink);throw new AssertionError("cancelled keyboard submitted");}catch(KeyboardText.RejectedText expected){}
        try{editor.commit(sink,"late callback");throw new AssertionError("invalidated keyboard committed");}catch(KeyboardText.RejectedText expected){}
        check(sink.events.isEmpty()&&!editor.stage("late"),"hidden/lifecycle-invalidated keyboard discards draft and rejects late callbacks");
        editor=new KeyboardText.Composition();editor.stage("new");editor.submit(sink);
        check(sink.events.size()==8&&sink.events.get(0).equals("110:true"),"new connection does not inherit a cancelled draft");
        try{router.sticks(Float.NaN,0,0,0,0,0);throw new AssertionError("NaN accepted");}catch(IOException expected){}
        consolePortLayout();
        wheelScroll();
        System.out.println("Controller/keyboard: movement, camera, mode, touch ownership, neutralization, ASCII/composition, atomic editor submission, queue refusal and late-callback checks passed");
    }
    /** A two-finger touch scroll: wheel notches at the fingers, X11 buttons 4 (up) and 5 (down), bounded per call. */
    static void wheelScroll()throws IOException {
        Sink sink=new Sink();GameInputRouter router=new GameInputRouter(sink);
        router.wheel(399,199,400,200,800,400,-2);
        check(sink.x==799&&sink.y==399&&sink.buttonEvents.equals(Arrays.asList(16,0,16,0))&&sink.mask==0,"two notches down at the fingers: "+sink.buttonEvents);
        router.button(GameInputRouter.Button.LT,true);sink.buttonEvents.clear();
        router.wheel(0,0,400,200,800,400,1);
        check(sink.x==0&&sink.y==0&&sink.buttonEvents.equals(Arrays.asList(9,1))&&sink.mask==1,"a held button stays held while the wheel turns: "+sink.buttonEvents);
        sink.buttonEvents.clear();router.wheel(0,0,400,200,800,400,100);
        check(sink.buttonEvents.size()==2*GameInputRouter.MAX_WHEEL_NOTCHES,"wheel notches per call are bounded");
        sink.buttonEvents.clear();router.wheel(0,0,400,200,800,400,0);
        check(sink.buttonEvents.isEmpty(),"no notch, no event");
        try{router.wheel(Float.NaN,0,400,200,800,400,1);throw new AssertionError("NaN wheel position accepted");}catch(IOException expected){}
        try{router.wheel(0,0,0,200,800,400,1);throw new AssertionError("wheel without geometry accepted");}catch(IOException expected){}
    }
    /** The ConsolePort layout: one fixed key per button, WASD movement, mouse stick, stick clicks as mouse buttons. */
    static void consolePortLayout()throws IOException {
        Sink sink=new Sink();GameInputRouter pad=new GameInputRouter(sink);
        check(pad.layout()==GameInputRouter.Layout.CLASSIC,"classic layout by default");
        pad.button(GameInputRouter.Button.A,true);
        pad.setLayout(GameInputRouter.Layout.CONSOLEPORT);
        check(sink.keys.isEmpty()&&sink.releases==1&&pad.layout()==GameInputRouter.Layout.CONSOLEPORT,"switching layouts releases held input");
        pad.sticks(-.7f,-.7f,0,0,0,0);
        check(sink.keys.equals(new HashSet<>(Arrays.asList((int)'w',(int)'a'))),"left stick sends W A S D");
        pad.sticks(.7f,.7f,0,0,0,0);
        check(sink.keys.equals(new HashSet<>(Arrays.asList((int)'s',(int)'d'))),"left stick backward and right");
        pad.sticks(0,0,1,0,0,0);
        check(sink.keys.isEmpty()&&sink.mask==0&&pad.hasStickMotion(),"right stick moves the mouse without holding a button");
        pad.step(.02);check(sink.dx==18,"ConsolePort stick speed");
        pad.sticks(0,0,0,0,0,0);
        Map<GameInputRouter.Button,Integer> expected=new LinkedHashMap<>();
        expected.put(GameInputRouter.Button.UP,0xffbe);expected.put(GameInputRouter.Button.RIGHT,0xffbf);
        expected.put(GameInputRouter.Button.DOWN,0xffc0);expected.put(GameInputRouter.Button.LEFT,0xffc1);
        expected.put(GameInputRouter.Button.SELECT,0xffc2);expected.put(GameInputRouter.Button.START,0xffc3);
        expected.put(GameInputRouter.Button.LB,0xffc4);expected.put(GameInputRouter.Button.RB,0xffc5);
        expected.put(GameInputRouter.Button.Y,0xffc6);expected.put(GameInputRouter.Button.B,0xffc7);
        expected.put(GameInputRouter.Button.A,0xffc8);expected.put(GameInputRouter.Button.X,0xffc9);
        expected.put(GameInputRouter.Button.LT,0xffe1);expected.put(GameInputRouter.Button.RT,0xffe3);
        for(Map.Entry<GameInputRouter.Button,Integer> entry:expected.entrySet()) {
            pad.button(entry.getKey(),true);
            check(sink.keys.equals(Collections.singleton(entry.getValue())),"ConsolePort key for "+entry.getKey());
            pad.button(entry.getKey(),false);check(sink.keys.isEmpty(),"ConsolePort key release for "+entry.getKey());
        }
        check(!pad.cursorMode(),"Y is a face button, not the pointer toggle");
        String calibration=GameInputRouter.CONSOLEPORT_CALIBRATION;
        String[] order={"CP_L_UP","CP_L_RIGHT","CP_L_DOWN","CP_L_LEFT","CP_X_LEFT","CP_X_RIGHT","CP_T1","CP_T2","CP_R_UP","CP_R_RIGHT","CP_R_DOWN","CP_R_LEFT"};
        for(int i=0;i<order.length;i++)check((" "+calibration+" ").contains(" "+order[i]+"=F"+(i+1)+" "),"calibration names the sent key for "+order[i]);
        pad.hat(0,-1);check(sink.keys.equals(Collections.singleton(0xffbe)),"D-pad hat sends the D-pad keys");
        pad.hat(0,0);check(sink.keys.isEmpty(),"centered hat releases");
        pad.button(GameInputRouter.Button.L3,true);check(sink.mask==1,"L3 is the left mouse button");
        pad.button(GameInputRouter.Button.R3,true);check(sink.mask==5,"R3 is the right mouse button");
        pad.button(GameInputRouter.Button.L3,false);pad.button(GameInputRouter.Button.R3,false);check(sink.mask==0,"stick clicks release");
        sink.events.clear();
        pad.sticks(0,-1,0,0,1,0);
        check(sink.events.equals(Arrays.asList("65505:true","119:true")),"LT is Shift, pressed before the key it modifies");
        pad.sticks(0,0,0,0,0,0);
        check(sink.events.equals(Arrays.asList("65505:true","119:true","119:false","65505:false")),"Shift is released after the key it modified");
        sink.events.clear();
        pad.sticks(0,0,0,0,0,1);pad.button(GameInputRouter.Button.A,true);
        check(sink.events.equals(Arrays.asList("65507:true","65480:true")),"RT is Ctrl");
        check(sink.mask==0,"ConsolePort triggers are keys, not mouse buttons");
        pad.setLayout(GameInputRouter.Layout.CLASSIC);
        check(sink.keys.isEmpty()&&sink.mask==0&&pad.layout()==GameInputRouter.Layout.CLASSIC,"returning to classic releases ConsolePort keys");
        pad.sticks(.7f,0,0,0,0,0);check(sink.keys.equals(Collections.singleton((int)'e')),"classic strafes with E again");
        try{pad.setLayout(null);throw new AssertionError("null layout accepted");}catch(IllegalArgumentException expectedFailure){}
    }
}
