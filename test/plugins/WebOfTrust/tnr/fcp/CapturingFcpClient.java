/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.tnr.fcp;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import plugins.WebOfTrust.SubscriptionManager;
import plugins.WebOfTrust.WebOfTrust;
import plugins.WebOfTrust.ui.fcp.FCPInterface;
import freenet.clients.fcp.FCPPluginConnection;
import freenet.clients.fcp.FCPPluginMessage;
import freenet.pluginmanager.PluginRespirator;

/**
 * An FCP client connection which records the messages which WoT sends to it, for testing the
 * event notifications of the {@link SubscriptionManager} without a node.
 *
 * In unit tests ({@link WebOfTrust#WebOfTrust(String)}) the SubscriptionManager never deploys
 * its notifications on its own, and the {@link FCPInterface} has no {@link PluginRespirator} to
 * look up the connection of a client. {@link #install(WebOfTrust)} gives the FCPInterface a
 * PluginRespirator which returns this connection for the ID {@link #getID()}; the test then
 * deploys the notifications by calling {@link SubscriptionManager#run()} directly. */
public final class CapturingFcpClient {

	private final UUID mID;

	private final FCPPluginConnection mConnection;

	private final List<FCPPluginMessage> mReceived = new ArrayList<FCPPluginMessage>();

	public CapturingFcpClient(UUID id) {
		mID = id;
		mConnection = (FCPPluginConnection)Proxy.newProxyInstance(
			FCPPluginConnection.class.getClassLoader(),
			new Class<?>[] { FCPPluginConnection.class },
			new InvocationHandler() {
				@Override public Object invoke(Object proxy, Method method, Object[] args) {
					String name = method.getName();
					if(name.equals("getID"))
						return mID;
					if(name.equals("toString"))
						return "CapturingFcpClient " + mID;
					if(name.equals("hashCode"))
						return mID.hashCode();
					if(name.equals("equals"))
						return proxy == args[0];
					if(name.equals("send") || name.equals("sendSynchronous")) {
						FCPPluginMessage message = null;
						for(Object arg : args) {
							if(arg instanceof FCPPluginMessage)
								message = (FCPPluginMessage)arg;
						}
						synchronized(mReceived) {
							mReceived.add(message);
						}
						// The client always processes the message successfully.
						return name.equals("send") ? null
							: FCPPluginMessage.constructSuccessReply(message);
					}
					throw new UnsupportedOperationException(method.toString());
				}
			});
	}

	public UUID getID() {
		return mID;
	}

	public FCPPluginConnection getConnection() {
		return mConnection;
	}

	/** @return The messages received since the previous call, and forgets them. */
	public List<FCPPluginMessage> takeReceived() {
		synchronized(mReceived) {
			List<FCPPluginMessage> result = new ArrayList<FCPPluginMessage>(mReceived);
			mReceived.clear();
			return result;
		}
	}

	/** Makes the {@link FCPInterface} of the given WebOfTrust deliver messages for the ID
	 *  {@link #getID()} to this client. */
	public void install(WebOfTrust wot) throws Exception {
		Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
		Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
		theUnsafe.setAccessible(true);
		Object unsafe = theUnsafe.get(null);
		Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
		// The constructor of PluginRespirator needs a node, so we do not call it.
		Respirator respirator = (Respirator)allocateInstance.invoke(unsafe, Respirator.class);
		respirator.mClient = this;
		FcpFixture.setField(wot.getFCPInterface(), "mPluginRespirator", respirator);
	}

	/** Only {@link #getPluginConnectionByID(UUID)} may be used, all other functions would fail
	 *  because the constructor is not run. */
	static final class Respirator extends PluginRespirator {
		CapturingFcpClient mClient;

		private Respirator() {
			super(null, null); // Never called, see install()
		}

		@Override public FCPPluginConnection getPluginConnectionByID(UUID connectionID)
				throws IOException {
			if(!connectionID.equals(mClient.getID()))
				throw new IOException("Unknown connection: " + connectionID);
			return mClient.getConnection();
		}
	}

}
