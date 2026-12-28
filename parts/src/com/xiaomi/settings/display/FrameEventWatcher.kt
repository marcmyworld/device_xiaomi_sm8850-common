/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.display

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.File
import java.io.FileDescriptor

/**
 * Calls [onFrame] on its own thread for every frame the display driver retires on any of the
 * given CRTCs. The SDE driver notifies the sysfs node retire_frame_event once per retired frame,
 * so this sees the first new frame of an otherwise static screen without polling.
 */
class FrameEventWatcher(private val nodes: List<File>, private val onFrame: () -> Unit) {

    private var thread: Thread? = null
    private var wakeFd: FileDescriptor? = null

    val isRunning: Boolean
        get() = thread != null

    fun start() {
        if (thread != null || nodes.isEmpty()) return
        val fds = nodes.mapNotNull { node ->
            runCatching { Os.open(node.path, OsConstants.O_RDONLY, 0) }
                .onFailure { Log.w(TAG, "Cannot open ${node.path}", it) }
                .getOrNull()
        }
        if (fds.isEmpty()) return
        val pipe =
            runCatching { Os.pipe() }.getOrElse {
                Log.w(TAG, "Cannot create the stop pipe", it)
                fds.forEach { fd -> closeQuietly(fd) }
                return
            }
        wakeFd = pipe[1]
        thread = Thread({ watch(fds, pipe[0]) }, TAG).apply { start() }
    }

    fun stop() {
        val fd = wakeFd ?: return
        runCatching { Os.write(fd, byteArrayOf(1), 0, 1) }
        closeQuietly(fd)
        wakeFd = null
        thread = null
    }

    private fun watch(fds: List<FileDescriptor>, stopFd: FileDescriptor) {
        val buffer = ByteArray(64)
        // sysfs only reports a change after the node was read once
        fds.forEach { rearm(it, buffer) }
        val pollFds =
            (fds.map { pollFd(it, OsConstants.POLLPRI or OsConstants.POLLERR) } +
                    pollFd(stopFd, OsConstants.POLLIN))
                .toTypedArray()
        try {
            while (true) {
                pollFds.forEach { it.revents = 0 }
                try {
                    Os.poll(pollFds, -1)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue
                    Log.w(TAG, "poll failed", e)
                    break
                }
                if (pollFds.last().revents.toInt() != 0) break
                var frame = false
                for (i in fds.indices) {
                    if (pollFds[i].revents.toInt() != 0) {
                        rearm(fds[i], buffer)
                        frame = true
                    }
                }
                if (frame) onFrame()
            }
        } finally {
            fds.forEach { closeQuietly(it) }
            closeQuietly(stopFd)
        }
    }

    private fun rearm(fd: FileDescriptor, buffer: ByteArray) {
        runCatching {
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            Os.read(fd, buffer, 0, buffer.size)
        }
    }

    private fun pollFd(fd: FileDescriptor, events: Int) =
        StructPollfd().apply {
            this.fd = fd
            this.events = events.toShort()
        }

    private fun closeQuietly(fd: FileDescriptor) {
        runCatching { Os.close(fd) }
    }

    companion object {
        private const val TAG = "XiaomiPartsFrameEvents"
    }
}
