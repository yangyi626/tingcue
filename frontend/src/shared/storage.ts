import type { Note } from "./types";
let opened: Promise<IDBDatabase> | undefined;
function database() {
  return (opened ??= new Promise((resolve, reject) => {
    const request = indexedDB.open("tingcue", 1);
    request.onupgradeneeded = () =>
      request.result.createObjectStore("sessions", { keyPath: "id" });
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  }));
}
async function transaction<T>(
  mode: IDBTransactionMode,
  action: (store: IDBObjectStore) => IDBRequest<T>,
) {
  const db = await database();
  return new Promise<T>((resolve, reject) => {
    const tx = db.transaction("sessions", mode);
    const req = action(tx.objectStore("sessions"));
    tx.oncomplete = () => resolve(req.result);
    tx.onabort = tx.onerror = () => reject(tx.error);
  });
}
export const saveNote = (note: Note) =>
  transaction("readwrite", (store) => store.put(note));
export const readNotes = (): Promise<Note[]> =>
  transaction("readonly", (store) => store.getAll());
