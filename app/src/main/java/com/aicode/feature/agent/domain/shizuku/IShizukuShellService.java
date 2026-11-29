/*
 * 手写的 IShizukuShellService（替代 aidl 工具生成）。
 *
 * 为什么手写：Android SDK 的 aidl 可执行文件是 x86-64 架构，
 * 在 ARM64 容器里无法执行（动态链接器不匹配），而整个工程只有这一个 .aidl。
 * 这里按 AIDL 生成规则手写等价实现，接口语义与事务号保持一致。
 */
package com.aicode.feature.agent.domain.shizuku;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

public interface IShizukuShellService extends IInterface {

    /** Shizuku 保留的销毁入口，事务号固定，不可改动。 */
    void destroy() throws RemoteException;

    Bundle exec(String command, int timeoutMs) throws RemoteException;

    abstract class Stub extends Binder implements IShizukuShellService {

        private static final String DESCRIPTOR = "com.aicode.feature.agent.domain.shizuku.IShizukuShellService";

        // 与 .aidl 里的 `= 16777114` 一致
        static final int TRANSACTION_destroy = 16777114;
        static final int TRANSACTION_exec = 1;

        public Stub() {
            this.attachInterface(this, DESCRIPTOR);
        }

        public static IShizukuShellService asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin instanceof IShizukuShellService) {
                return (IShizukuShellService) iin;
            }
            return new Proxy(obj);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            String descriptor = DESCRIPTOR;
            switch (code) {
                case INTERFACE_TRANSACTION: {
                    reply.writeString(descriptor);
                    return true;
                }
                case TRANSACTION_destroy: {
                    data.enforceInterface(descriptor);
                    this.destroy();
                    reply.writeNoException();
                    return true;
                }
                case TRANSACTION_exec: {
                    data.enforceInterface(descriptor);
                    String _arg0 = data.readString();
                    int _arg1 = data.readInt();
                    Bundle _result = this.exec(_arg0, _arg1);
                    reply.writeNoException();
                    if (_result != null) {
                        reply.writeInt(1);
                        _result.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    } else {
                        reply.writeInt(0);
                    }
                    return true;
                }
                default: {
                    return super.onTransact(code, data, reply, flags);
                }
            }
        }

        private static class Proxy implements IShizukuShellService {

            private final IBinder mRemote;

            Proxy(IBinder remote) {
                mRemote = remote;
            }

            @Override
            public IBinder asBinder() {
                return mRemote;
            }

            public String getInterfaceDescriptor() {
                return DESCRIPTOR;
            }

            @Override
            public void destroy() throws RemoteException {
                Parcel _data = Parcel.obtain();
                Parcel _reply = Parcel.obtain();
                try {
                    _data.writeInterfaceToken(DESCRIPTOR);
                    mRemote.transact(TRANSACTION_destroy, _data, _reply, 0);
                    _reply.readException();
                } finally {
                    _reply.recycle();
                    _data.recycle();
                }
            }

            @Override
            public Bundle exec(String command, int timeoutMs) throws RemoteException {
                Parcel _data = Parcel.obtain();
                Parcel _reply = Parcel.obtain();
                Bundle _result;
                try {
                    _data.writeInterfaceToken(DESCRIPTOR);
                    _data.writeString(command);
                    _data.writeInt(timeoutMs);
                    mRemote.transact(TRANSACTION_exec, _data, _reply, 0);
                    _reply.readException();
                    if (_reply.readInt() != 0) {
                        _result = Bundle.CREATOR.createFromParcel(_reply);
                    } else {
                        _result = null;
                    }
                } finally {
                    _reply.recycle();
                    _data.recycle();
                }
                return _result;
            }
        }
    }
}
