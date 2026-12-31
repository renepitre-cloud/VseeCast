"""Opens the Sender window for a few seconds on Windows and checks the recording box. (c) 2026 RPautomation"""
import os, sys, tempfile, time, tkinter, tkinter.messagebox

sys.path.insert(0, "sender")
import vseecast_sender as v

folder = tempfile.mkdtemp()
v.CONFIG_PATH = os.path.join(folder, "config.json")
v.DEFAULT_LIBRARY = folder
tkinter.messagebox.showerror = lambda *a, **k: print("showerror:", a)
errors = []
tkinter.Tk.report_callback_exception = lambda self, *a: errors.append(a)


def short_loop(self, n=0):
    end = time.time() + 6
    while time.time() < end:
        self.update()
        time.sleep(0.02)
    print("status:", self.rec_status.get())
    print("window:", self.winfo_width(), "x", self.winfo_height(), " needs:", self.winfo_reqheight())
    assert "PIN" in self.rec_status.get()
    assert os.path.isdir(os.path.join(folder, "Recordings"))
    self.on_close()
    end = time.time() + 1
    while time.time() < end:
        try:
            self.update()
        except tkinter.TclError:
            break


tkinter.Tk.mainloop = short_loop
v.run_gui()
assert not errors, errors
print("GUI OK")
