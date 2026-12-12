import fs from "fs";
import path from "path";
import crypto from "crypto";
export function writeJsonAtomically(filePath, value) {
    const directory = path.dirname(filePath);
    const temporaryPath = path.join(directory, `.${path.basename(filePath)}.${process.pid}.${crypto.randomBytes(8).toString("hex")}.tmp`);
    try {
        fs.writeFileSync(temporaryPath, JSON.stringify(value, null, 2), "utf-8");
        fs.renameSync(temporaryPath, filePath);
    }
    catch (error) {
        try {
            if (fs.existsSync(temporaryPath))
                fs.unlinkSync(temporaryPath);
        }
        catch {
            // Preserve the original write or rename error.
        }
        throw error;
    }
}
