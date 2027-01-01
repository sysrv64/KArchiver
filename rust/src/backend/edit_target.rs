//! Shared writers keep the original atomic path transaction in ordinary mode.
//! An isolated rewrite owns only a scratch descriptor. Only the parent can commit.
use crate::error::Result;
use crate::io_util::AtomicFile;
use std::fs::File;
use std::path::Path;

#[derive(Clone, Copy)]
pub(crate) enum EditTarget<'a> {
    Path(&'a Path),
    #[cfg(feature = "isolated-zip-inspection")]
    Worker(&'a super::inspection::edit::Files),
}

pub(crate) struct EditOutput(Option<AtomicFile>);

impl EditOutput {
    pub(crate) fn commit(self) -> Result<()> {
        self.0.map_or(Ok(()), AtomicFile::commit)
    }
}

impl EditTarget<'_> {
    pub(crate) fn output(self) -> Result<(EditOutput, File)> {
        match self {
            Self::Path(path) => {
                let atomic = AtomicFile::new(path)?;
                let file = File::options()
                    .write(true)
                    .create_new(true)
                    .open(atomic.path())?;
                Ok((EditOutput(Some(atomic)), file))
            }
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Worker(files) => Ok((EditOutput(None), files.output.try_clone()?)),
        }
    }

    pub(crate) fn addition(self, path: &Path, _name: &str) -> Result<File> {
        match self {
            Self::Path(_) => Ok(File::open(path)?),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Worker(files) => Ok(files
                .additions
                .get(_name)
                .ok_or_else(|| crate::ArchiveError::invalid("missing addition"))?
                .try_clone()?),
        }
    }

    pub(crate) fn addition_time(self, path: &Path, _name: &str) -> Option<std::time::SystemTime> {
        match self {
            Self::Path(_) => std::fs::metadata(path).ok()?.modified().ok(),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Worker(files) => files.additions.get(_name)?.metadata().ok()?.modified().ok(),
        }
    }
}
