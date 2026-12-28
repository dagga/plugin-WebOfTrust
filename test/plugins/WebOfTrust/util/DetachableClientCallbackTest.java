/* This code is part of WoT, a plugin for Freenet. It is distributed
 * under the GNU General Public License, version 2 (or at your option
 * any later version). See http://www.gnu.org/ for details of the GPL. */
package plugins.WebOfTrust.util;

import static org.junit.Assert.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import freenet.client.ClientMetadata;
import freenet.client.FetchResult;
import freenet.client.async.ClientBaseCallback;
import freenet.client.async.ClientGetCallback;
import freenet.client.async.ClientPutCallback;
import freenet.client.async.USKRetrieverCallback;
import freenet.node.RequestClient;
import freenet.support.api.Bucket;
import freenet.support.io.ArrayBucket;

/** Tests {@link DetachableClientCallback}. */
public final class DetachableClientCallbackTest {

	private static final Class<?>[] INTERFACES = {
		ClientBaseCallback.class, ClientGetCallback.class, ClientPutCallback.class,
		USKRetrieverCallback.class };

	/** The calls which the target has received. */
	private final List<String> mCalls = new ArrayList<>();

	private final RequestClient mRequestClient = new RequestClient() {
		@Override public boolean persistent() { return false; }
		@Override public boolean realTimeFlag() { return false; }
	};

	private final DetachableClientCallback mCallback = new DetachableClientCallback(
		Proxy.newProxyInstance(getClass().getClassLoader(), INTERFACES, new InvocationHandler() {
			@Override public Object invoke(Object proxy, Method method, Object[] args) {
				mCalls.add(describe(method, args));
				if(method.getReturnType() == short.class)
					return method.getName().equals("getPollingPriorityNormal") ? (short)3 : (short)2;
				return method.getReturnType() == RequestClient.class ? mRequestClient : null;
			}
		}));

	private static String describe(Method method, Object[] args) {
		return method.getName() + Arrays.toString(method.getParameterTypes())
			+ (args == null ? "[]" : Arrays.toString(args));
	}

	/** Calls all functions of all interfaces with null, except for the given data. */
	private List<String> callAll(Bucket metadata, FetchResult result) throws Exception {
		List<String> calls = new ArrayList<>();
		for(Class<?> type : INTERFACES) {
			for(Method method : type.getDeclaredMethods()) {
				Class<?>[] types = method.getParameterTypes();
				Object[] args = new Object[types.length];
				for(int i = 0; i < types.length; ++i) {
					if(types[i] == Bucket.class)
						args[i] = metadata;
					else if(types[i] == FetchResult.class)
						args[i] = result;
					else if(types[i] == long.class)
						args[i] = 5L;
				}
				method.invoke(mCallback, args);
				calls.add(describe(method, args.length == 0 ? null : args));
			}
		}
		return calls;
	}

	private static final class CountingBucket extends ArrayBucket {
		int mFreed = 0;

		@Override public void free() {
			++mFreed;
			super.free();
		}

		/** That of the parent class throws after free(). */
		@Override public String toString() {
			return "Bucket@" + System.identityHashCode(this);
		}
	}

	@Test public void testEverythingIsPassedOn() throws Exception {
		CountingBucket metadata = new CountingBucket();
		CountingBucket data = new CountingBucket();
		List<String> expected = callAll(metadata, new FetchResult(new ClientMetadata(), data));
		assertEquals(expected, mCalls);
		assertEquals(12, mCalls.size());
		assertSame(mRequestClient, mCallback.getRequestClient());
		assertEquals(3, mCallback.getPollingPriorityNormal());
		assertEquals(2, mCallback.getPollingPriorityProgress());
		// This is up to the target.
		assertEquals(0, metadata.mFreed);
		assertEquals(0, data.mFreed);
	}

	@Test public void testNothingIsPassedOnAfterDetach() throws Exception {
		mCallback.getRequestClient();
		mCallback.getPollingPriorityNormal();
		mCallback.getPollingPriorityProgress();
		mCallback.detach();
		mCalls.clear();
		
		CountingBucket metadata = new CountingBucket();
		CountingBucket data = new CountingBucket();
		callAll(metadata, new FetchResult(new ClientMetadata(), data));
		assertEquals(new ArrayList<String>(), mCalls);
		assertEquals(1, metadata.mFreed);
		assertEquals("By onSuccess() and onFound()", 2, data.mFreed);
		
		// The node may still ask for these.
		assertSame(mRequestClient, mCallback.getRequestClient());
		assertEquals(3, mCallback.getPollingPriorityNormal());
		assertEquals(2, mCallback.getPollingPriorityProgress());
	}

}
