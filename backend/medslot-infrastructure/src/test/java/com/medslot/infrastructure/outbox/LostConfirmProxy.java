package com.medslot.infrastructure.outbox;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;

/** Test-only TCP relay dropping broker Basic.Ack frames, forwarding the real AMQP handshake. */
final class LostConfirmProxy implements AutoCloseable {
    final CountDownLatch ackDropped=new CountDownLatch(1);
    private final ServerSocket listener;
    private volatile Socket client, broker;
    LostConfirmProxy(String host,int port) throws Exception {
        listener=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
        var accept=new Thread(()->{
            try {
                client=listener.accept();broker=new Socket(host,port);
                var outbound=new Thread(()->{
                    try { client.getInputStream().transferTo(broker.getOutputStream()); }
                    catch(Exception expectedOnClose) { }
                });outbound.setDaemon(true);outbound.start();
                var in=new DataInputStream(broker.getInputStream());var out=client.getOutputStream();
                while(!client.isClosed()) {
                    var header=new byte[7];in.readFully(header);
                    int size=((header[3]&255)<<24)|((header[4]&255)<<16)|((header[5]&255)<<8)|(header[6]&255);
                    if(size<0||size>1048576)throw new IllegalStateException("Unexpected test frame size");
                    var payload=new byte[size+1];in.readFully(payload);
                    boolean ack=header[0]==1&&size>=4&&payload[0]==0&&payload[1]==60&&payload[2]==0&&payload[3]==80;
                    if(ack) {ackDropped.countDown();continue;}
                    out.write(header);out.write(payload);out.flush();
                }
            } catch(Exception expectedOnClose) { }
        });accept.setDaemon(true);accept.start();
    }
    int port(){return listener.getLocalPort();}
    @Override public void close() throws Exception {
        listener.close();if(client!=null)client.close();if(broker!=null)broker.close();
    }
}
